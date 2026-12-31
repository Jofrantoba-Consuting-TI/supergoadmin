package com.jofrantoba.go.adaptador.cupo;

import com.jofrantoba.go.adaptador.jdbc.FuenteDatosMultiTenantHikari;
import com.jofrantoba.go.adaptador.rotacion.OpcionesRotacion;
import com.jofrantoba.go.adaptador.transporte.ModoTransporte;
import com.jofrantoba.go.adaptador.valkey.RegistroGeneracionValkey;
import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.utility.DockerImageName;
import redis.clients.jedis.JedisPooled;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * CR-G3-9 · El cupo protege la BD al autoescalar: el criterio se mide en PostgreSQL
 * ({@code pg_stat_activity}), contando conexiones <b>abiertas</b>, no prestadas.
 */
class CupoPoolPostgresTest {

    private static GenericContainer<?> pg;
    private static GenericContainer<?> valkey;
    private static JedisPooled jedis;
    private static Connection admin;

    @BeforeAll
    static void arriba() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        pg = new GenericContainer<>(DockerImageName.parse("postgres:16-alpine"))
                .withEnv("POSTGRES_PASSWORD", "postgres").withExposedPorts(5432)
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));
        valkey = new GenericContainer<>(DockerImageName.parse("valkey/valkey:8.1-alpine")).withExposedPorts(6379);
        Startables.deepStart(pg, valkey).join();
        jedis = new JedisPooled(valkey.getHost(), valkey.getMappedPort(6379));
        admin = DriverManager.getConnection(
                "jdbc:postgresql://" + pg.getHost() + ":" + pg.getMappedPort(5432) + "/postgres", "postgres", "postgres");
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

    private static FuenteDatosMultiTenantHikari replica(ControlCupos control, Duration espera) {
        return replica(control, espera, null);
    }

    private static FuenteDatosMultiTenantHikari replica(ControlCupos control, Duration espera, OpcionesRotacion rotacion) {
        return new FuenteDatosMultiTenantHikari(
                (e, r) -> Optional.of(new Descriptor("d", e, r, "POSTGRESQL", pg.getHost(), pg.getMappedPort(5432),
                        "postgres", "SET_ROLE", "x")),
                d -> new CredencialEfimera("app", "app".toCharArray(), "l", Instant.now().plusSeconds(3600)),
                new PropagadorIdentidadPostgres(), 10, ModoTransporte.PLANO, null, rotacion,
                new OpcionesCupo(control, espera));
    }

    private static Concesion concesion(String empresa, String rol) {
        Instant n = Instant.now();
        return new Concesion("c", empresa, rol, "ana@" + empresa, n, n.plusSeconds(900));
    }

    private static int abiertas() throws SQLException {
        try (Statement s = admin.createStatement();
             var r = s.executeQuery("select count(*) from pg_stat_activity where usename = 'app'")) {
            r.next();
            return r.getInt(1);
        }
    }

    @Test
    void al_escalar_replicas_nunca_se_superan_las_abiertas_y_todas_atienden() throws Exception {
        EscalarConCupo.verificar(jedis, "POSTGRESQL", pg.getMappedPort(5432), "postgres", "app", "app",
                new PropagadorIdentidadPostgres(), "select pg_sleep(0.01)", admin,
                "select count(*) from pg_stat_activity where usename = 'app'");
    }

    @Test
    void una_ociosa_se_cede_a_otra_replica_y_con_todo_ocupado_falla_al_vencer_la_espera() throws Exception {
        var control = new ControlCuposValkey(jedis, 1, "go:");
        try (var a = replica(control, Duration.ofSeconds(5)); var b = replica(control, Duration.ofSeconds(1))) {
            a.getConnection(concesion("ociosa", "lectura")).close(); // queda abierta en el pool de a
            assertEquals(1, control.enUso("ociosa"));
            try (Connection c = b.getConnection(concesion("ociosa", "lectura"))) {
                assertTrue(c.isValid(1));
                long t = System.nanoTime();
                assertThrows(CupoAgotadoException.class, () -> b.getConnection(concesion("ociosa", "escritura")));
                assertTrue(System.nanoTime() - t < Duration.ofSeconds(4).toNanos());
            }
        }
    }

    @Test
    void rotar_con_el_cupo_lleno_pasa_al_pool_nuevo_sin_superar_el_limite() throws Exception {
        var control = new ControlCuposValkey(jedis, 1, "go:");
        var registro = new RegistroGeneracionValkey(jedis, "go:");
        AtomicInteger revocadas = new AtomicInteger();
        var rotacion = OpcionesRotacion.porDefecto(registro, lease -> revocadas.incrementAndGet(), "r1");
        try (var a = replica(control, Duration.ofSeconds(5), rotacion)) {
            a.getConnection(concesion("rota", "lectura")).close();
            long vigente = registro.avanzar("rota", "lectura");
            long hasta = System.nanoTime() + Duration.ofSeconds(8).toNanos();
            int maximo = 0;
            while ((revocadas.get() == 0 || !registro.anteriores("rota", "lectura", vigente).isEmpty())
                    && System.nanoTime() < hasta) {
                maximo = Math.max(maximo, abiertas());
                a.getConnection(concesion("rota", "lectura")).close();
                Thread.sleep(20);
            }
            assertTrue(revocadas.get() > 0 && registro.anteriores("rota", "lectura", vigente).isEmpty(),
                    "no queda ninguna credencial anterior");
            assertEquals(1, maximo);
            a.getConnection(concesion("rota", "lectura")).close();
            assertEquals(1, control.enUso("rota"));
        }
    }

    @Test
    void ceder_con_transaccion_abierta_la_revierte() throws Exception {
        try (Statement s = admin.createStatement()) {
            s.execute("create table t(x int); grant all on t to app");
        }
        var control = new ControlCuposValkey(jedis, 1, "go:");
        try (var a = replica(control, Duration.ofSeconds(5)); var b = replica(control, Duration.ofSeconds(8))) {
            Connection c = a.getConnection(concesion("tx", "lectura"));
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                s.execute("insert into t values (1)");
            }
            Thread devuelve = new Thread(() -> {
                try {
                    Thread.sleep(2000);
                    c.close();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            devuelve.start();
            try (Connection otra = b.getConnection(concesion("tx", "lectura"));
                 Statement s = otra.createStatement(); var r = s.executeQuery("select count(*) from t")) {
                r.next();
                assertEquals(0, r.getInt(1));
            }
            devuelve.join();
        }
    }
}
