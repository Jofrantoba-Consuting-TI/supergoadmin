package com.jofrantoba.go.adaptador;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.FuenteDatosMultiTenant;
import com.jofrantoba.go.cp.adaptador.FuenteDatosMultiTenantJdbc;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadSqlServer;
import com.jofrantoba.go.cp.proceso.ProcesoDatasource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * INC-04 · Walking skeleton en <b>SQL Server 2022</b> (N3) por los <b>mismos puertos</b> y
 * el mismo Process. Única diferencia vs PG/MySQL: el adaptador
 * {@link PropagadorIdentidadSqlServer} (SESSION_CONTEXT) y la forma de URL (AC-15).
 *
 * <p><b>Nota:</b> OpenBao 2.2.0 no trae {@code mssql-database-plugin} de fábrica, así que
 * aquí la credencial se entrega por el <b>mismo puerto</b> {@link ProveedorCredencial} pero
 * <b>estática</b> (login least-privilege {@code go_app}). La credencial <i>dinámica</i> para
 * SQL Server queda como residual (registrar el plugin mssql externo, o usar Vault): el puerto
 * no cambia.
 */
class FlujoDatosSqlServerTest {

    private static final String SA_PASS = "Str0ng!Passw0rd";
    private static final String APP_PASS = "App!Passw0rd123";

    private static GenericContainer<?> mssql;
    private static FuenteDatosMultiTenant fuente;

    private static final Concesion CONCESION = new Concesion(
            "c-1", "empresa-a", "lectura", "ana@empresa-a",
            Instant.now(), Instant.now().plusSeconds(1800));

    @BeforeAll
    static void arriba() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");

        mssql = new GenericContainer<>(DockerImageName.parse("mcr.microsoft.com/mssql/server:2022-latest"))
                .withEnv("ACCEPT_EULA", "Y")
                .withEnv("MSSQL_SA_PASSWORD", SA_PASS)
                .withExposedPorts(1433)
                .waitingFor(Wait.forLogMessage(".*SQL Server is now ready for client connections.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(5)));
        mssql.start();

        prepararBaseDatos();

        Descriptor d = new Descriptor("desc-ms", "empresa-a", "lectura", "SQLSERVER",
                mssql.getHost(), mssql.getMappedPort(1433), "appdb", "SESSION_CONTEXT",
                "sqlserver:static/go_app");

        // Mismo Process y mismos puertos; la credencial llega por ProveedorCredencial (aquí estática).
        var servicio = new ProcesoDatasource(
                (e, r) -> Optional.of(d),
                desc -> new CredencialEfimera("go_app", APP_PASS.toCharArray(),
                        "static-no-openbao", Instant.now().plusSeconds(3600)));
        fuente = new FuenteDatosMultiTenantJdbc(
                servicio,
                (url, usuario, secreto) -> DriverManager.getConnection(
                        url + ";encrypt=false;trustServerCertificate=true", usuario, new String(secreto)),
                new PropagadorIdentidadSqlServer());
    }

    @AfterAll
    static void abajo() {
        if (mssql != null) mssql.stop();
    }

    @Test
    void flujo_rector_en_sqlserver_por_los_mismos_puertos() throws Exception {
        try (Connection c = fuente.getConnection(CONCESION);
             Statement st = c.createStatement()) {

            try (ResultSet rs = st.executeQuery(
                    "SELECT CAST(SESSION_CONTEXT(N'go_usuario_final') AS NVARCHAR(128))")) {
                rs.next();
                assertEquals("ana@empresa-a", rs.getString(1)); // identidad propagada (SESSION_CONTEXT)
            }
            try (ResultSet rs = st.executeQuery("SELECT SUSER_SNAME()")) {
                rs.next();
                assertFalse(rs.getString(1).equalsIgnoreCase("sa"), "usuario de app least-privilege, no sa");
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM dbo.t_demo")) {
                rs.next();
                assertEquals(1, rs.getInt(1)); // consulta respeta el GRANT SELECT
            }
        }
    }

    // --- preparación de la BD como sa (SQL Server no tiene init-dir) ---

    private static void prepararBaseDatos() throws Exception {
        String urlSa = "jdbc:sqlserver://" + mssql.getHost() + ":" + mssql.getMappedPort(1433)
                + ";encrypt=false;trustServerCertificate=true";
        try (Connection c = conectarSaConReintento(urlSa);
             Statement st = c.createStatement()) {
            st.execute("IF DB_ID('appdb') IS NULL CREATE DATABASE appdb");
            st.execute("USE appdb; "
                    + "IF OBJECT_ID('dbo.t_demo') IS NULL CREATE TABLE dbo.t_demo(id INT PRIMARY KEY, dato NVARCHAR(50)); "
                    + "IF NOT EXISTS(SELECT 1 FROM dbo.t_demo) INSERT INTO dbo.t_demo VALUES (1, N'uno');");
            // Login de aplicación least-privilege (solo SELECT en dbo).
            st.execute("IF SUSER_ID('go_app') IS NULL CREATE LOGIN [go_app] WITH PASSWORD = '" + APP_PASS + "'");
            st.execute("USE appdb; "
                    + "IF USER_ID('go_app') IS NULL CREATE USER [go_app] FOR LOGIN [go_app]; "
                    + "GRANT SELECT ON SCHEMA::dbo TO [go_app];");
        }
    }

    /** El SA tarda unos segundos en quedar operativo tras el log de "ready"; reintentamos. */
    private static Connection conectarSaConReintento(String urlSa) throws Exception {
        SQLException ultima = null;
        for (int i = 0; i < 30; i++) {
            try {
                return DriverManager.getConnection(urlSa, "sa", SA_PASS);
            } catch (SQLException e) {
                ultima = e;
                Thread.sleep(3000);
            }
        }
        throw ultima;
    }
}
