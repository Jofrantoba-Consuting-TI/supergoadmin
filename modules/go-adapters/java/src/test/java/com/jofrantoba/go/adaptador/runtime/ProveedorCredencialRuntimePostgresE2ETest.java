package com.jofrantoba.go.adaptador.runtime;

import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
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
 * P0-04 perfil <i>runtime-owned</i> en PostgreSQL: el runtime genera la contraseña, el motor solo guarda el verificador
 * SCRAM, la credencial hereda el rol de grupo, se pueden tener dos generaciones (rotación) y la revocación la borra.
 */
class ProveedorCredencialRuntimePostgresE2ETest {

    private static GenericContainer<?> pg;
    private static String url;
    private static PGSimpleDataSource admin;

    @BeforeAll
    static void arriba() throws Exception {
        pg = new GenericContainer<>("postgres:16-alpine").withEnv("POSTGRES_PASSWORD", "postgres").withExposedPorts(5432)
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));
        pg.start();
        url = "jdbc:postgresql://" + pg.getHost() + ":" + pg.getMappedPort(5432) + "/postgres";
        admin = new PGSimpleDataSource();
        admin.setUrl(url);
        admin.setUser("postgres");
        admin.setPassword("postgres");
        try (Connection c = admin.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE ROLE rol_app_lectura NOLOGIN");
            s.execute("CREATE TABLE t (x int)");
            s.execute("INSERT INTO t VALUES (1)");
            s.execute("GRANT SELECT ON t TO rol_app_lectura");
        }
    }

    @AfterAll
    static void abajo() {
        if (pg != null) {
            pg.stop();
        }
    }

    private static Descriptor descriptor() {
        return new Descriptor("d", "empresa-a", "lectura", "POSTGRESQL", pg.getHost(), pg.getMappedPort(5432), "postgres",
                "SET_ROLE", "rol_app_lectura");
    }

    private static String passwordHash(String usuario) throws SQLException {
        try (Connection c = admin.getConnection(); var ps = c.prepareStatement("SELECT rolpassword FROM pg_authid WHERE rolname = ?")) {
            ps.setString(1, usuario);
            try (ResultSet r = ps.executeQuery()) {
                return r.next() ? r.getString(1) : null;
            }
        }
    }

    private static boolean existe(String usuario) throws SQLException {
        try (Connection c = admin.getConnection(); var ps = c.prepareStatement("SELECT 1 FROM pg_roles WHERE rolname = ?")) {
            ps.setString(1, usuario);
            try (ResultSet r = ps.executeQuery()) {
                return r.next();
            }
        }
    }

    @Test
    void el_runtime_genera_la_clave_y_el_motor_solo_guarda_el_verificador_scram() throws Exception {
        var proveedor = new ProveedorCredencialRuntimePostgres(admin, Duration.ofMinutes(15), 5);
        CredencialEfimera c = proveedor.obtener(descriptor());
        String clave = new String(c.secreto());

        assertTrue(ProveedorCredencialRuntimePostgres.NOMBRE.matcher(c.usuario()).matches(), c.usuario());
        assertEquals(c.usuario(), c.leaseId());
        // La credencial sirve y hereda el rol de grupo (SELECT sobre t).
        try (Connection s = DriverManager.getConnection(url, c.usuario(), clave); Statement st = s.createStatement();
             ResultSet r = st.executeQuery("SELECT x FROM t")) {
            assertTrue(r.next());
            assertEquals(1, r.getInt(1));
        }
        // El motor NO guarda la contraseña en claro: solo el verificador SCRAM-SHA-256.
        String hash = passwordHash(c.usuario());
        assertTrue(hash != null && hash.startsWith("SCRAM-SHA-256$"), hash);
        assertFalse(hash.contains(clave), "la contraseña en claro no debe estar en pg_authid");
        c.limpiar();
    }

    @Test
    void dos_generaciones_conviven_para_rotar_sin_cortar() throws Exception {
        var proveedor = new ProveedorCredencialRuntimePostgres(admin, Duration.ofMinutes(15), 5);
        CredencialEfimera v1 = proveedor.obtener(descriptor());
        CredencialEfimera v2 = proveedor.obtener(descriptor());
        assertNotEquals(v1.usuario(), v2.usuario(), "cada generación es un rol distinto");
        for (CredencialEfimera c : new CredencialEfimera[]{v1, v2}) {
            try (Connection s = DriverManager.getConnection(url, c.usuario(), new String(c.secreto()))) {
                assertTrue(s.isValid(2));
            }
            c.limpiar();
        }
    }

    @Test
    void revocar_borra_el_rol_y_es_idempotente() throws Exception {
        var proveedor = new ProveedorCredencialRuntimePostgres(admin, Duration.ofMinutes(15), 5);
        var revocador = new RevocadorCredencialRuntimePostgres(admin);
        CredencialEfimera c = proveedor.obtener(descriptor());
        String clave = new String(c.secreto());
        assertTrue(existe(c.usuario()));

        revocador.revocar(c.leaseId());
        assertFalse(existe(c.usuario()), "el rol debe desaparecer");
        assertThrows(SQLException.class, () -> DriverManager.getConnection(url, c.usuario(), clave).close());
        revocador.revocar(c.leaseId()); // idempotente: repetirlo no falla
        c.limpiar();
    }

    @Test
    void no_borra_un_rol_ajeno() {
        var revocador = new RevocadorCredencialRuntimePostgres(admin);
        assertThrows(ProveedorCredencialRuntimePostgres.CredencialRuntimeException.class, () -> revocador.revocar("postgres"));
    }
}
