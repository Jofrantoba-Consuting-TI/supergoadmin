package com.jofrantoba.go.adaptador.definicion;

import com.jofrantoba.go.adaptador.cupo.ControlCuposValkey;
import com.jofrantoba.go.adaptador.cupo.CupoAgotadoException;
import com.jofrantoba.go.adaptador.cupo.LimitesDefinidos;
import com.jofrantoba.go.adaptador.cupo.OpcionesCupo;
import com.jofrantoba.go.adaptador.jdbc.FuenteDatosMultiTenantHikari;
import com.jofrantoba.go.adaptador.rotacion.OpcionesRotacion;
import com.jofrantoba.go.adaptador.transporte.ModoTransporte;
import com.jofrantoba.go.adaptador.transporte.TransporteBd;
import com.jofrantoba.go.adaptador.valkey.RegistroGeneracionValkey;
import com.jofrantoba.go.adaptador.valkey.RepositorioDefinicionPoolValkey;
import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadMultimotor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.lifecycle.Startables;
import redis.clients.jedis.JedisPooled;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Queue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Una aplicación con dos bases de motores distintos de la misma empresa: {@code ventas} (PostgreSQL) y
 * {@code rrhh} (MySQL). Paridad con la suite .NET.
 */
class MultiplesBasesTest {

    private static final byte[] K = "sello-lab-32-bytes-aes256-xxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final String E = "empresa-a";
    private static GenericContainer<?> pg;
    private static GenericContainer<?> mysql;
    private static GenericContainer<?> valkey;
    private static JedisPooled jedis;

    private RegistroGeneracionValkey generaciones;
    private FuenteDatosMultiTenantHikari fuente;

    @BeforeAll
    static void arrancar() throws Exception {
        pg = new GenericContainer<>("postgres:16-alpine").withEnv("POSTGRES_PASSWORD", "postgres")
                .withExposedPorts(5432)
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));
        mysql = new GenericContainer<>("mysql:8.0").withEnv("MYSQL_ROOT_PASSWORD", "root").withEnv("MYSQL_DATABASE", "rrhh")
                .withCommand("--default-authentication-plugin=mysql_native_password").withExposedPorts(3306)
                .waitingFor(Wait.forLogMessage(".*ready for connections.*port: 3306.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(3)));
        valkey = new GenericContainer<>("valkey/valkey:8.1-alpine").withExposedPorts(6379)
                .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1));
        Startables.deepStart(pg, mysql, valkey).join();
        jedis = new JedisPooled(valkey.getHost(), valkey.getMappedPort(6379));
        sql(Files.readString(Path.of("../sql/definiciones-pool.sql")));
        sql("CREATE DATABASE ventas");
        sql("CREATE DATABASE ventas2");
    }

    @AfterAll
    static void parar() {
        jedis.close();
        for (GenericContainer<?> c : List.of(valkey, mysql, pg)) {
            c.stop();
        }
    }

    @BeforeEach
    void definir() throws SQLException {
        definir(Duration.ofMillis(500));
    }

    private void definir(Duration espera) throws SQLException {
        jedis.flushAll();
        sql("DELETE FROM go_definicion_pool");
        sql("DELETE FROM go_fuente");
        sql("DELETE FROM go_empresa");
        sql("INSERT INTO go_empresa VALUES ('empresa-a')");
        sql("INSERT INTO go_fuente VALUES ('empresa-a', 'ventas', 'POSTGRESQL', '%s', %d, 'ventas', 3), ('empresa-a', 'rrhh', 'MYSQL', '%s', %d, 'rrhh', 2)"
                .formatted(pg.getHost(), pg.getMappedPort(5432), mysql.getHost(), mysql.getMappedPort(3306)));
        sql("INSERT INTO go_definicion_pool VALUES ('d-v', 'empresa-a', 'ventas', 'lectura', 'SET_ROLE', 'pg', 10), "
                + "('d-r', 'empresa-a', 'rrhh', 'lectura', 'SET_ROLE', 'my', 5)");
        var definiciones = new RepositorioDefinicionPoolValkey(new RepositorioDefinicionPoolJdbc(central()), jedis, K, "go:");
        generaciones = new RegistroGeneracionValkey(jedis, "go:");
        fuente = new FuenteDatosMultiTenantHikari(definiciones,
                d -> d.secretoRef().equals("pg") ? credencial("postgres", "postgres") : credencial("root", "root"),
                new PropagadorIdentidadMultimotor(), 99, d -> new TransporteBd(ModoTransporte.PLANO, null),
                OpcionesRotacion.porDefecto(generaciones, lease -> { }, "replica-1"),
                new OpcionesCupo(new ControlCuposValkey(jedis, new LimitesDefinidos(definiciones), "go:"), espera));
    }

    @AfterEach
    void cerrar() {
        fuente.close();
    }

    private static CredencialEfimera credencial(String usuario, String clave) {
        return new CredencialEfimera(usuario, clave.toCharArray(), "", Instant.now().plusSeconds(3600));
    }

    private static PGSimpleDataSource central() {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setURL("jdbc:postgresql://" + pg.getHost() + ":" + pg.getMappedPort(5432) + "/postgres");
        ds.setUser("postgres");
        ds.setPassword("postgres");
        return ds;
    }

    private static void sql(String s) throws SQLException {
        try (var cx = central().getConnection(); var st = cx.createStatement()) {
            st.execute(s);
        }
    }

    private static String leer(Connection cx, String q) throws SQLException {
        try (var st = cx.createStatement(); var rs = st.executeQuery(q)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private Connection abrir(String base) {
        return abrir(base, "ana");
    }

    private Connection abrir(String base, String usuario) {
        Instant ahora = Instant.now();
        return fuente.getConnection(new Concesion("c", E, "lectura", usuario, ahora, ahora.plusSeconds(60), base));
    }

    private static void esperar(Callable<Boolean> listo) throws Exception {
        long fin = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!listo.call()) {
            assertTrue(System.nanoTime() < fin, "el cambio no se aplicó en 20 s");
            Thread.sleep(200);
        }
    }

    private int hastaElLimite(String base) throws SQLException {
        List<Connection> abiertas = new ArrayList<>();
        try {
            while (true) {
                abiertas.add(abrir(base));
            }
        } catch (CupoAgotadoException e) {
            assertTrue(e.getMessage().endsWith("empresa-a, fuente " + base), e.getMessage());
            return abiertas.size();
        } finally {
            for (Connection c : abiertas) {
                c.close();
            }
        }
    }

    @Test
    void usa_las_dos_a_la_vez_cada_una_con_su_motor_y_la_identidad_del_usuario() throws Exception {
        try (Connection v = abrir("ventas"); Connection r = abrir("rrhh", "luis")) {
            assertEquals("ventas/ana", leer(v, "SELECT current_database() || '/' || current_setting('go.usuario_final')"));
            assertEquals("rrhh/luis", leer(r, "SELECT CONCAT(DATABASE(), '/', @go_usuario_final)"));
        }
        assertEquals(10, fuente.maximoActual(E, "ventas", "lectura"));
        assertEquals(5, fuente.maximoActual(E, "rrhh", "lectura"));
        assertThrows(NoSuchElementException.class, () -> abrir("principal")); // no se definió
        assertThrows(NoSuchElementException.class, () -> abrir("compras"));
    }

    @Test
    void con_carga_cruzada_ninguna_peticion_recibe_la_base_o_el_usuario_de_otra() throws Exception {
        cerrar();
        definir(Duration.ofSeconds(5)); // 4 hilos por 2 lugares: con 500 ms alguno se queda sin turno de vez en cuando
        Queue<String> fallos = new ConcurrentLinkedQueue<>();
        List<Thread> hilos = new ArrayList<>();
        for (int h = 0; h < 8; h++) {
            String base = h % 2 == 0 ? "ventas" : "rrhh";
            String usuario = "u" + h;
            String q = h % 2 == 0 ? "SELECT current_database() || '/' || current_setting('go.usuario_final')"
                    : "SELECT CONCAT(DATABASE(), '/', @go_usuario_final)";
            hilos.add(Thread.ofVirtual().start(() -> {
                for (int i = 0; i < 200; i++) {
                    try (Connection c = abrir(base, usuario)) {
                        String visto = leer(c, q);
                        if (!visto.equals(base + "/" + usuario)) {
                            fallos.add(visto);
                        }
                    } catch (Exception e) {
                        fallos.add(e.toString());
                    }
                }
            }));
        }
        for (Thread t : hilos) {
            t.join();
        }
        assertEquals(List.of(), List.copyOf(fallos));
    }

    @Test
    void agotar_el_limite_de_una_no_quita_conexiones_a_la_otra() throws Exception {
        try (Connection a = abrir("rrhh"); Connection b = abrir("rrhh")) {
            assertThrows(CupoAgotadoException.class, () -> abrir("rrhh"));
            assertEquals(3, hastaElLimite("ventas"));
        }
        assertEquals(2, hastaElLimite("rrhh"));
    }

    @Test
    void rotar_una_no_toca_el_pool_de_la_otra() throws Exception {
        String ventas;
        String rrhh;
        try (Connection v = abrir("ventas"); Connection r = abrir("rrhh")) {
            ventas = leer(v, "SELECT pg_backend_pid()");
            rrhh = leer(r, "SELECT CONNECTION_ID()");
        }
        generaciones.avanzar(E, "rrhh:lectura");
        esperar(() -> {
            try (Connection r = abrir("rrhh")) {
                return !leer(r, "SELECT CONNECTION_ID()").equals(rrhh);
            }
        });
        try (Connection v = abrir("ventas")) {
            assertEquals(ventas, leer(v, "SELECT pg_backend_pid()"));
        }
        esperar(() -> generaciones.anteriores(E, "rrhh:lectura", Long.MAX_VALUE).size() == 1); // solo la nueva
        assertNotEquals(0, generaciones.actual(E, "rrhh:lectura"));
        assertEquals(0, generaciones.actual(E, "ventas:lectura"));
    }

    @Test
    void desactivar_una_la_cierra_y_la_otra_sigue() throws Exception {
        abrir("ventas").close();
        abrir("rrhh").close();
        sql("UPDATE go_fuente SET activa = false WHERE fuente = 'rrhh'");
        esperar(() -> {
            try (Connection c = abrir("rrhh")) {
                return false;
            } catch (NoSuchElementException e) {
                return true;
            }
        });
        esperar(() -> generaciones.anteriores(E, "rrhh:lectura", Long.MAX_VALUE).isEmpty());
        try (Connection v = abrir("ventas")) {
            assertEquals("ventas", leer(v, "SELECT current_database()"));
        }
    }

    @Test
    void si_una_base_deja_de_responder_la_otra_ni_se_frena_ni_deja_de_recibir_cambios() throws Exception {
        abrir("ventas").close();
        abrir("rrhh").close();
        AtomicBoolean seguir = new AtomicBoolean(true);
        AtomicLong peorMs = new AtomicLong();
        AtomicInteger atendidas = new AtomicInteger();
        Queue<String> fallos = new ConcurrentLinkedQueue<>();
        List<Thread> hilos = new ArrayList<>();
        mysql.getDockerClient().pauseContainerCmd(mysql.getContainerId()).exec();
        try {
            for (int i = 0; i < 4; i++) { // la aplicación insiste con la que no responde
                hilos.add(Thread.ofPlatform().daemon().start(() -> {
                    while (seguir.get()) {
                        try {
                            abrir("rrhh").close();
                        } catch (Exception e) {
                            // es lo esperado mientras no responda
                        }
                    }
                }));
            }
            generaciones.avanzar(E, "rrhh:lectura"); // y además hay que cambiarle el pool
            Thread sana = Thread.ofPlatform().start(() -> {
                while (seguir.get()) {
                    long t = System.nanoTime();
                    try (Connection v = abrir("ventas")) {
                        leer(v, "SELECT 1");
                        atendidas.incrementAndGet();
                    } catch (Exception e) {
                        fallos.add(e + " / " + e.getCause());
                    }
                    peorMs.accumulateAndGet((System.nanoTime() - t) / 1_000_000, Math::max);
                }
            });
            Thread.sleep(3000);
            sql("UPDATE go_fuente SET base_datos = 'ventas2' WHERE fuente = 'ventas'");
            long cambio = System.nanoTime();
            esperar(() -> {
                try (Connection v = abrir("ventas")) {
                    return leer(v, "SELECT current_database()").equals("ventas2");
                }
            });
            long aplicadoMs = (System.nanoTime() - cambio) / 1_000_000;
            seguir.set(false);
            sana.join();
            assertEquals(List.of(), List.copyOf(fallos));
            assertTrue(atendidas.get() > 100, "atendidas: " + atendidas);
            assertTrue(peorMs.get() < 2000, "peor espera en ventas: " + peorMs + " ms");
            assertTrue(aplicadoMs < 13_000, "el cambio de ventas tardó " + aplicadoMs + " ms");
            System.out.printf("[GO-MULTI] con rrhh sin responder: ventas %d atendidas, peor %d ms, cambio en %d ms%n",
                    atendidas.get(), peorMs.get(), aplicadoMs);
        } finally {
            seguir.set(false);
            mysql.getDockerClient().unpauseContainerCmd(mysql.getContainerId()).exec();
        }
        for (Thread t : hilos) {
            t.join(40_000);
        }
        esperar(() -> { // al volver, se recupera sola
            try (Connection r = abrir("rrhh")) {
                return leer(r, "SELECT DATABASE()").equals("rrhh");
            } catch (RuntimeException e) {
                return false;
            }
        });
    }
}
