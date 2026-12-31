package com.jofrantoba.go.adaptador.cupo;

import com.jofrantoba.go.adaptador.jdbc.FuenteDatosMultiTenantHikari;
import com.jofrantoba.go.adaptador.rotacion.TerminadorSesionesJdbc;
import com.jofrantoba.go.adaptador.transporte.ModoTransporte;
import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.lifecycle.Startables;
import redis.clients.jedis.JedisPooled;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Auditoría P0-01 y P0-02: el lugar no se libera si la sesión puede seguir en PostgreSQL. En todos los casos el
 * límite es 1 y manda lo que se ve en el servidor. Paridad con CupoDudosoE2E de .NET.
 */
class CupoDudosoTest {

    private static final Duration VIGENCIA = Duration.ofSeconds(1);
    private static GenericContainer<?> pg;
    private static GenericContainer<?> valkey;
    private static JedisPooled jedis;
    private static Connection admin;

    @BeforeAll
    static void arriba() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        pg = new GenericContainer<>("postgres:16-alpine").withEnv("POSTGRES_PASSWORD", "postgres").withExposedPorts(5432)
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));
        valkey = new GenericContainer<>("valkey/valkey:8.1-alpine").withExposedPorts(6379);
        Startables.deepStart(pg, valkey).join();
        jedis = new JedisPooled(valkey.getHost(), valkey.getMappedPort(6379));
        admin = DriverManager.getConnection(url(pg.getMappedPort(5432)), "postgres", "postgres");
        try (Statement s = admin.createStatement()) {
            s.execute("create role app login password 'app'");
        }
    }

    @AfterAll
    static void abajo() throws Exception {
        if (admin != null) admin.close();
        if (jedis != null) jedis.close();
        if (valkey != null) valkey.stop();
        if (pg != null) pg.stop();
    }

    @BeforeEach
    void limpio() throws Exception {
        esperar(() -> abiertas() == 0);
        jedis.flushAll();
        jedis.set("go:cupos:epoca", "0"); // libro nuevo: ninguna réplica tiene conexiones
    }

    private static String url(int puerto) {
        return "jdbc:postgresql://127.0.0.1:" + puerto + "/postgres";
    }

    private static int abiertas() throws SQLException {
        try (Statement s = admin.createStatement();
             var r = s.executeQuery("select count(*) from pg_stat_activity where usename = 'app'")) {
            r.next();
            return r.getInt(1);
        }
    }

    private static void esperar(Callable<Boolean> que) throws Exception {
        long fin = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (!que.call()) {
            assertTrue(System.nanoTime() < fin, "no ocurrió a tiempo");
            Thread.sleep(50);
        }
    }

    private static ControlCuposValkey control(JedisPooled j) {
        return new ControlCuposValkey(j, 1, "go:", VIGENCIA).reteniendoInciertos();
    }

    /** Todas las réplicas usan el mismo descriptor; {@code puerto} es por dónde llega esta. */
    private static FuenteDatosMultiTenantHikari replica(JedisPooled j, int puerto) {
        return new FuenteDatosMultiTenantHikari(
                (e, r) -> Optional.of(new Descriptor("d", e, r, "POSTGRESQL", "127.0.0.1", puerto, "postgres", "SET_ROLE", "x")),
                d -> new CredencialEfimera("app", "app".toCharArray(), "", Instant.now().plusSeconds(3600)),
                new PropagadorIdentidadPostgres(), 5, ModoTransporte.PLANO, null, null,
                new OpcionesCupo(control(j), Duration.ofMillis(1500)));
    }

    private static Connection abrir(FuenteDatosMultiTenantHikari f) {
        return f.getConnection(new Concesion("c", "e", "lectura", "ana", Instant.now(), Instant.now().plusSeconds(900)));
    }

    private static ConciliadorCupos conciliador(int puerto) {
        return new ConciliadorCupos(control(jedis),
                (e, r) -> Optional.of(new Descriptor("d", e, r, "POSTGRESQL", "127.0.0.1", puerto, "postgres", "SET_ROLE", "x")),
                new TerminadorSesionesJdbc(d -> DriverManager.getConnection(url(pg.getMappedPort(5432)), "postgres", "postgres")));
    }

    /** Otra réplica sana pide una conexión: no debe conseguirla mientras la primera sesión siga en el servidor. */
    private static void nadieMasEntra(String caso) throws Exception {
        try (var otra = replica(jedis, pg.getMappedPort(5432))) {
            RuntimeException e = null;
            Connection c = null;
            try {
                c = abrir(otra);
            } catch (RuntimeException x) {
                e = x;
            }
            int n = abiertas();
            System.out.println("[GO-DUDA] " + caso + ": sesiones en PostgreSQL con límite 1: " + n);
            if (c != null) c.close();
            assertEquals(1, n, caso);
            assertTrue(e != null, "debió quedarse esperando lugar");
        }
    }

    @Test
    void cierre_con_la_red_cortada() throws Exception {
        try (var red = new Red(pg.getMappedPort(5432))) {
            var f = replica(jedis, red.puerto());
            abrir(f).close();
            assertEquals(1, abiertas());
            red.muda = true;
            f.close();
            nadieMasEntra("cierre con la red cortada");
            red.cortarServidor();
            esperar(() -> abiertas() == 0);
            assertEquals(1, conciliador(red.puerto()).conciliar().liberados());
            try (var otra = replica(jedis, pg.getMappedPort(5432)); Connection c = abrir(otra)) {
                assertTrue(c.isValid(2));
            }
        }
    }

    @Test
    void apertura_que_se_corta_cuando_el_servidor_ya_la_acepto() throws Exception {
        try (var red = new Red(pg.getMappedPort(5432))) {
            // AuthenticationOk: 'R', longitud 8, código 0.
            red.cortarAnte = b -> new String(b, java.nio.charset.StandardCharsets.ISO_8859_1).contains("R\0\0\0\b\0\0\0\0");
            var f = replica(jedis, red.puerto());
            assertThrows(RuntimeException.class, () -> abrir(f));
            f.close();
            assertTrue(red.corto);
            assertEquals(1, abiertas(), "la sesión existe aunque la réplica recibió un error");
            nadieMasEntra("apertura cortada");
        }
    }

    @Test
    void apertura_que_llega_tarde_cuando_su_lugar_ya_es_de_otra() throws Exception {
        try (var red = new Red(pg.getMappedPort(5432)); var redValkey = new Red(valkey.getMappedPort(6379));
             var j = new JedisPooled("127.0.0.1", redValkey.puerto()); var lenta = replica(j, red.puerto());
             var otra = replica(jedis, pg.getMappedPort(5432))) {
            red.detenida = true;
            var tarde = CompletableFuture.supplyAsync(() -> abrir(lenta));
            esperar(() -> jedis.hlen("go:e:cupo:sesiones") == 1);
            redValkey.muda = true; // como si el proceso se hubiera congelado: ni renueva ni se entera
            Thread.sleep(1300);
            var conciliador = conciliador(red.puerto());
            conciliador.conciliar();
            assertEquals(1, conciliador.conciliar().liberados(), "comprobado dos veces: no había sesión");
            Connection c = abrir(otra);
            redValkey.muda = false;
            red.detenida = false;
            Object r = tarde.handle((x, e) -> x != null ? x : e).get();
            int n = abiertas();
            System.out.println("[GO-DUDA] apertura tardía: sesiones en PostgreSQL con límite 1: " + n);
            assertEquals(1, n, "" + r);
            assertFalse(r instanceof Connection);
            c.close();
        }
    }

    @Test
    void si_valkey_pierde_su_contenido_nadie_abre_hasta_que_las_vivas_se_anoten() throws Exception {
        try (var f = replica(jedis, pg.getMappedPort(5432)); Connection c = abrir(f)) {
            jedis.flushAll();
            nadieMasEntra("Valkey vacío");
            esperar(() -> control(jedis).enUso("e") == 1);
            assertTrue(c.isValid(2));
        }
    }

    @Test
    void un_servidor_que_rechaza_la_entrada_no_gasta_lugares() throws Exception {
        try (var f = replica(jedis, 1)) { // nadie escucha ahí
            assertThrows(RuntimeException.class, () -> abrir(f));
        }
        esperar(() -> control(jedis).enUso("e") == 0);
    }
}
