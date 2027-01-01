package com.jofrantoba.go.adaptador.runtime;

import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.microsoft.sqlserver.jdbc.SQLServerDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P0-04 perfil <i>runtime-owned</i> en SQL Server: el runtime genera la contraseña, el motor solo guarda el verificador
 * ({@code 0x0200...}), la credencial hereda el rol de base, conviven dos generaciones y la revocación borra usuario y login.
 */
class ProveedorCredencialRuntimeSqlServerE2ETest {

    private static final String SA = "Strong!Passw0rd";
    private static GenericContainer<?> ms;
    private static String base; // jdbc:sqlserver://host:port
    private static SQLServerDataSource admin;

    private static String url(String usuario, String clave) {
        return base + ";databaseName=testdb;encrypt=false;trustServerCertificate=true;user=" + usuario + ";password=" + clave;
    }

    @BeforeAll
    static void arriba() throws Exception {
        ms = new GenericContainer<>("mcr.microsoft.com/mssql/server:2022-latest")
                .withEnv("ACCEPT_EULA", "Y")
                .withEnv("MSSQL_SA_PASSWORD", SA)
                .withExposedPorts(1433)
                .waitingFor(Wait.forLogMessage(".*SQL Server is now ready for client connections.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(4)));
        ms.start();
        base = "jdbc:sqlserver://" + ms.getHost() + ":" + ms.getMappedPort(1433);
        admin = new SQLServerDataSource();
        admin.setURL(base + ";encrypt=false;trustServerCertificate=true");
        admin.setUser("sa");
        admin.setPassword(SA);
        esperarConexion(Duration.ofMinutes(2));
        try (Connection c = admin.getConnection(); Statement s = c.createStatement()) {
            s.execute("IF DB_ID('testdb') IS NULL CREATE DATABASE testdb");
        }
        try (Connection c = admin.getConnection(); Statement s = c.createStatement()) {
            c.setCatalog("testdb");
            s.execute("CREATE ROLE rol_app_lectura");
            s.execute("CREATE TABLE t (x int)");
            s.execute("INSERT INTO t VALUES (1)");
            s.execute("GRANT SELECT ON OBJECT::t TO rol_app_lectura");
        }
    }

    private static void esperarConexion(Duration tope) throws InterruptedException {
        long fin = System.nanoTime() + tope.toNanos();
        SQLException ultimo = null;
        while (System.nanoTime() < fin) {
            try (Connection c = admin.getConnection()) {
                c.isValid(2);
                return;
            } catch (SQLException e) {
                ultimo = e;
                Thread.sleep(1000);
            }
        }
        throw new IllegalStateException("SQL Server no aceptó conexiones a tiempo", ultimo);
    }

    @AfterAll
    static void abajo() {
        if (ms != null) {
            ms.stop();
        }
    }

    private static Descriptor descriptor() {
        return new Descriptor("d", "empresa-a", "lectura", "SQLSERVER", ms.getHost(), ms.getMappedPort(1433), "testdb",
                "SET_ROLE", "rol_app_lectura");
    }

    private static byte[] passwordHash(String usuario) throws SQLException {
        try (Connection c = admin.getConnection();
             var ps = c.prepareStatement("SELECT password_hash FROM sys.sql_logins WHERE name = ?")) {
            ps.setString(1, usuario);
            try (ResultSet r = ps.executeQuery()) {
                return r.next() ? r.getBytes(1) : null;
            }
        }
    }

    private static boolean existe(String usuario) throws SQLException {
        try (Connection c = admin.getConnection();
             var ps = c.prepareStatement("SELECT 1 FROM sys.sql_logins WHERE name = ?")) {
            ps.setString(1, usuario);
            try (ResultSet r = ps.executeQuery()) {
                return r.next();
            }
        }
    }

    @Test
    void el_runtime_genera_la_clave_y_el_motor_solo_guarda_el_verificador() throws Exception {
        var proveedor = new ProveedorCredencialRuntimeSqlServer(admin, Duration.ofMinutes(15));
        CredencialEfimera c = proveedor.obtener(descriptor());
        String clave = new String(c.secreto());

        assertTrue(ProveedorCredencialRuntimeSqlServer.NOMBRE.matcher(c.usuario()).matches(), c.usuario());
        assertTrue(c.leaseId().endsWith(c.usuario()) && c.leaseId().startsWith("testdb"), c.leaseId());
        try (Connection s = DriverManager.getConnection(url(c.usuario(), clave)); Statement st = s.createStatement();
             ResultSet r = st.executeQuery("SELECT x FROM t")) {
            assertTrue(r.next());
            assertEquals(1, r.getInt(1));
        }
        byte[] hash = passwordHash(c.usuario());
        assertTrue(hash != null && hash.length >= 2 && hash[0] == 0x02 && hash[1] == 0x00, "cabecera 0x0200");
        assertFalse(new String(hash, java.nio.charset.StandardCharsets.ISO_8859_1).contains(clave), "sin clave en claro");
        c.limpiar();
    }

    @Test
    void dos_generaciones_conviven_para_rotar_sin_cortar() throws Exception {
        var proveedor = new ProveedorCredencialRuntimeSqlServer(admin, Duration.ofMinutes(15));
        CredencialEfimera v1 = proveedor.obtener(descriptor());
        CredencialEfimera v2 = proveedor.obtener(descriptor());
        assertNotEquals(v1.usuario(), v2.usuario());
        for (CredencialEfimera c : new CredencialEfimera[]{v1, v2}) {
            try (Connection s = DriverManager.getConnection(url(c.usuario(), new String(c.secreto())))) {
                assertTrue(s.isValid(2));
            }
            c.limpiar();
        }
    }

    @Test
    void revocar_borra_usuario_y_login_y_es_idempotente() throws Exception {
        var proveedor = new ProveedorCredencialRuntimeSqlServer(admin, Duration.ofMinutes(15));
        var revocador = new RevocadorCredencialRuntimeSqlServer(admin);
        CredencialEfimera c = proveedor.obtener(descriptor());
        String clave = new String(c.secreto());
        assertTrue(existe(c.usuario()));

        revocador.revocar(c.leaseId());
        assertFalse(existe(c.usuario()), "el login debe desaparecer");
        assertThrows(SQLException.class, () -> DriverManager.getConnection(url(c.usuario(), clave)).close());
        revocador.revocar(c.leaseId()); // idempotente
        c.limpiar();
    }

    @Test
    void no_borra_un_login_ajeno() {
        var revocador = new RevocadorCredencialRuntimeSqlServer(admin);
        assertThrows(CredencialRuntimeException.class, () -> revocador.revocar("testdb\u001fsa"));
    }
}
