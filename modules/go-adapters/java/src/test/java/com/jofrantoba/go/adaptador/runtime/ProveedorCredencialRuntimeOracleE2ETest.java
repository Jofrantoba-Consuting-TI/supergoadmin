package com.jofrantoba.go.adaptador.runtime;

import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import oracle.jdbc.datasource.impl.OracleDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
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
 * P0-04 perfil <i>runtime-owned</i> en Oracle. <b>Pendiente de certificar en el equipo de 32 GB</b>: el contenedor de Oracle
 * es pesado y el verificador 12c {@code T:} / {@code IDENTIFIED BY VALUES} deben validarse contra una instancia real. Se
 * ejecuta solo si está la variable de entorno {@code GO_ORACLE_E2E=1}; si no, se salta (no corre en la máquina de 8 GB).
 *
 * <p>Comprueba que el runtime genera la contraseña, que el motor solo guarda el verificador (no la clave en claro), la
 * convivencia de dos generaciones y la revocación.
 */
@EnabledIfEnvironmentVariable(named = "GO_ORACLE_E2E", matches = "1")
class ProveedorCredencialRuntimeOracleE2ETest {

    private static final String SYS_PWD = "oracle";
    private static GenericContainer<?> ora;
    private static String url; // jdbc:oracle:thin:@//host:port/FREEPDB1
    private static OracleDataSource admin;
    /** Solo para leer sys.user$: desde Oracle 23, SYSTEM no tiene READ sobre ella (ORA-41900). El proveedor sigue usando SYSTEM. */
    private static OracleDataSource sysdba;

    @BeforeAll
    static void arriba() throws Exception {
        ora = new GenericContainer<>("gvenzl/oracle-free:23-slim")
                .withEnv("ORACLE_PASSWORD", SYS_PWD)
                .withExposedPorts(1521)
                .waitingFor(Wait.forLogMessage(".*DATABASE IS READY TO USE.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(5)));
        ora.start();
        url = "jdbc:oracle:thin:@//" + ora.getHost() + ":" + ora.getMappedPort(1521) + "/FREEPDB1";
        admin = new OracleDataSource();
        admin.setURL(url);
        admin.setUser("system");
        admin.setPassword(SYS_PWD);
        sysdba = new OracleDataSource();
        sysdba.setURL(url);
        sysdba.setUser("sys");
        sysdba.setPassword(SYS_PWD);
        java.util.Properties comoSysdba = new java.util.Properties();
        comoSysdba.setProperty("internal_logon", "sysdba");
        sysdba.setConnectionProperties(comoSysdba);
        try (Connection c = admin.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE ROLE rol_app_lectura");
            s.execute("CREATE TABLE t (x number)");
            s.execute("INSERT INTO t VALUES (1)");
            s.execute("GRANT SELECT ON t TO rol_app_lectura");
        }
    }

    @AfterAll
    static void abajo() {
        if (ora != null) {
            ora.stop();
        }
    }

    private static Descriptor descriptor() {
        return new Descriptor("d", "empresa-a", "lectura", "ORACLE", ora.getHost(), ora.getMappedPort(1521), "FREEPDB1",
                "SET_ROLE", "rol_app_lectura");
    }

    private static String verificador(String usuario) throws SQLException {
        try (Connection c = sysdba.getConnection();
             var ps = c.prepareStatement("SELECT spare4 FROM sys.user$ WHERE name = ?")) {
            ps.setString(1, usuario);
            try (ResultSet r = ps.executeQuery()) {
                return r.next() ? r.getString(1) : null;
            }
        }
    }

    private static boolean existe(String usuario) throws SQLException {
        try (Connection c = admin.getConnection();
             var ps = c.prepareStatement("SELECT 1 FROM dba_users WHERE username = ?")) {
            ps.setString(1, usuario);
            try (ResultSet r = ps.executeQuery()) {
                return r.next();
            }
        }
    }

    @Test
    void el_runtime_genera_la_clave_y_el_motor_solo_guarda_el_verificador() throws Exception {
        var proveedor = new ProveedorCredencialRuntimeOracle(admin, Duration.ofMinutes(15));
        CredencialEfimera c = proveedor.obtener(descriptor());
        String clave = new String(c.secreto());

        assertTrue(ProveedorCredencialRuntimeOracle.NOMBRE.matcher(c.usuario()).matches(), c.usuario());
        assertEquals(c.usuario(), c.leaseId());
        try (Connection s = DriverManager.getConnection(url, c.usuario(), clave); Statement st = s.createStatement();
             ResultSet r = st.executeQuery("SELECT x FROM system.t")) {
            assertTrue(r.next());
            assertEquals(1, r.getInt(1));
        }
        String v = verificador(c.usuario());
        assertTrue(v != null && v.contains("T:"), v);
        assertFalse(v.contains(clave), "la contraseña en claro no debe estar en sys.user$");
        c.limpiar();
    }

    @Test
    void dos_generaciones_conviven_para_rotar_sin_cortar() throws Exception {
        var proveedor = new ProveedorCredencialRuntimeOracle(admin, Duration.ofMinutes(15));
        CredencialEfimera v1 = proveedor.obtener(descriptor());
        CredencialEfimera v2 = proveedor.obtener(descriptor());
        assertNotEquals(v1.usuario(), v2.usuario());
        for (CredencialEfimera c : new CredencialEfimera[]{v1, v2}) {
            try (Connection s = DriverManager.getConnection(url, c.usuario(), new String(c.secreto()))) {
                assertTrue(s.isValid(2));
            }
            c.limpiar();
        }
    }

    @Test
    void revocar_borra_el_usuario_y_es_idempotente() throws Exception {
        var proveedor = new ProveedorCredencialRuntimeOracle(admin, Duration.ofMinutes(15));
        var revocador = new RevocadorCredencialRuntimeOracle(admin);
        CredencialEfimera c = proveedor.obtener(descriptor());
        String clave = new String(c.secreto());
        assertTrue(existe(c.usuario()));

        revocador.revocar(c.leaseId());
        assertFalse(existe(c.usuario()), "el usuario debe desaparecer");
        assertThrows(SQLException.class, () -> DriverManager.getConnection(url, c.usuario(), clave).close());
        revocador.revocar(c.leaseId()); // idempotente
        c.limpiar();
    }

    @Test
    void no_borra_un_usuario_ajeno() {
        var revocador = new RevocadorCredencialRuntimeOracle(admin);
        assertThrows(CredencialRuntimeException.class, () -> revocador.revocar("SYSTEM"));
    }
}
