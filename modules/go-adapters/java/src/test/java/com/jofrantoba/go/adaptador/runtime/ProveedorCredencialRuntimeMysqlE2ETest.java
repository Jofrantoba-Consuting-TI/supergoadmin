package com.jofrantoba.go.adaptador.runtime;

import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.mysql.cj.jdbc.MysqlDataSource;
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
 * P0-04 perfil <i>runtime-owned</i> en MySQL 8: el runtime genera la contraseña, el motor solo guarda el verificador
 * {@code caching_sha2_password} ({@code $A$005$...}), la credencial hereda el rol, conviven dos generaciones y la
 * revocación borra el usuario.
 */
class ProveedorCredencialRuntimeMysqlE2ETest {

    private static GenericContainer<?> my;
    private static String base; // jdbc:mysql://host:port
    private static MysqlDataSource admin;

    private static String url(String usuario, String clave) {
        return base + "/testdb?allowPublicKeyRetrieval=true&useSSL=false&user=" + usuario + "&password=" + clave;
    }

    @BeforeAll
    static void arriba() throws Exception {
        my = new GenericContainer<>("mysql:8.0")
                .withEnv("MYSQL_ROOT_PASSWORD", "root")
                .withEnv("MYSQL_ROOT_HOST", "%")
                .withEnv("MYSQL_DATABASE", "testdb")
                .withExposedPorts(3306)
                .waitingFor(Wait.forLogMessage(".*ready for connections.*", 2).withStartupTimeout(Duration.ofMinutes(3)));
        my.start();
        base = "jdbc:mysql://" + my.getHost() + ":" + my.getMappedPort(3306);
        admin = new MysqlDataSource();
        admin.setUrl(base + "/?allowPublicKeyRetrieval=true&useSSL=false");
        admin.setUser("root");
        admin.setPassword("root");
        // La imagen oficial reinicia el servidor tras la inicialización: la 1.ª conexión puede caer en esa ventana.
        esperarConexion(Duration.ofMinutes(2));
        try (Connection c = admin.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE ROLE 'rol_app_lectura'");
            s.execute("CREATE TABLE testdb.t (x int)");
            s.execute("INSERT INTO testdb.t VALUES (1)");
            s.execute("GRANT SELECT ON testdb.t TO 'rol_app_lectura'");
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
        throw new IllegalStateException("MySQL no aceptó conexiones a tiempo", ultimo);
    }

    @AfterAll
    static void abajo() {
        if (my != null) {
            my.stop();
        }
    }

    private static Descriptor descriptor() {
        return new Descriptor("d", "empresa-a", "lectura", "MYSQL", my.getHost(), my.getMappedPort(3306), "testdb",
                "SET_ROLE", "rol_app_lectura");
    }

    private static String authString(String usuario) throws SQLException {
        try (Connection c = admin.getConnection();
             var ps = c.prepareStatement("SELECT authentication_string FROM mysql.user WHERE user = ?")) {
            ps.setString(1, usuario);
            try (ResultSet r = ps.executeQuery()) {
                return r.next() ? r.getString(1) : null;
            }
        }
    }

    private static boolean existe(String usuario) throws SQLException {
        try (Connection c = admin.getConnection();
             var ps = c.prepareStatement("SELECT 1 FROM mysql.user WHERE user = ?")) {
            ps.setString(1, usuario);
            try (ResultSet r = ps.executeQuery()) {
                return r.next();
            }
        }
    }

    @Test
    void el_runtime_genera_la_clave_y_el_motor_solo_guarda_el_verificador() throws Exception {
        var proveedor = new ProveedorCredencialRuntimeMysql(admin, Duration.ofMinutes(15), 5);
        CredencialEfimera c = proveedor.obtener(descriptor());
        String clave = new String(c.secreto());

        assertTrue(ProveedorCredencialRuntimeMysql.NOMBRE.matcher(c.usuario()).matches(), c.usuario());
        assertEquals(c.usuario(), c.leaseId());
        try (Connection s = DriverManager.getConnection(url(c.usuario(), clave)); Statement st = s.createStatement();
             ResultSet r = st.executeQuery("SELECT x FROM t")) {
            assertTrue(r.next());
            assertEquals(1, r.getInt(1));
        }
        String auth = authString(c.usuario());
        assertTrue(auth != null && auth.startsWith("$A$"), auth);
        assertFalse(auth.contains(clave), "la contraseña en claro no debe estar en mysql.user");
        c.limpiar();
    }

    @Test
    void dos_generaciones_conviven_para_rotar_sin_cortar() throws Exception {
        var proveedor = new ProveedorCredencialRuntimeMysql(admin, Duration.ofMinutes(15), 5);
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
    void revocar_borra_el_usuario_y_es_idempotente() throws Exception {
        var proveedor = new ProveedorCredencialRuntimeMysql(admin, Duration.ofMinutes(15), 5);
        var revocador = new RevocadorCredencialRuntimeMysql(admin);
        CredencialEfimera c = proveedor.obtener(descriptor());
        String clave = new String(c.secreto());
        assertTrue(existe(c.usuario()));

        revocador.revocar(c.leaseId());
        assertFalse(existe(c.usuario()), "el usuario debe desaparecer");
        assertThrows(SQLException.class, () -> DriverManager.getConnection(url(c.usuario(), clave)).close());
        revocador.revocar(c.leaseId()); // idempotente
        c.limpiar();
    }

    @Test
    void no_borra_un_usuario_ajeno() {
        var revocador = new RevocadorCredencialRuntimeMysql(admin);
        assertThrows(CredencialRuntimeException.class, () -> revocador.revocar("root"));
    }
}
