package com.jofrantoba.go.adaptador.definicion;

import com.jofrantoba.go.adaptador.cupo.ControlCuposValkey;
import com.jofrantoba.go.adaptador.cupo.CupoAgotadoException;
import com.jofrantoba.go.adaptador.cupo.LimitesDefinidos;
import com.jofrantoba.go.adaptador.cupo.OpcionesCupo;
import com.jofrantoba.go.adaptador.jdbc.FuenteDatosMultiTenantHikari;
import com.jofrantoba.go.adaptador.transporte.ModoTransporte;
import com.jofrantoba.go.adaptador.valkey.RepositorioDefinicionPoolValkey;
import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Fuentes;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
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
import java.util.concurrent.Callable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pools y límites definidos en el PostgreSQL central, con caché en Valkey. Paridad con la suite .NET. */
class DefinicionCentralTest {

    private static final byte[] K = "sello-lab-32-bytes-aes256-xxxxxx".getBytes(StandardCharsets.UTF_8);
    private static GenericContainer<?> pg;
    private static GenericContainer<?> valkey;
    private static JedisPooled jedis;

    private FuenteDatosMultiTenantHikari fuente;

    @BeforeAll
    static void arrancar() throws Exception {
        pg = new GenericContainer<>("postgres:16-alpine").withEnv("POSTGRES_PASSWORD", "postgres")
                .withExposedPorts(5432)
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));
        valkey = new GenericContainer<>("valkey/valkey:8.1-alpine").withExposedPorts(6379)
                .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1));
        pg.start();
        valkey.start();
        jedis = new JedisPooled(valkey.getHost(), valkey.getMappedPort(6379));
        sql(Files.readString(Path.of("../sql/definiciones-pool.sql")));
        for (String bd : List.of("bd_a", "bd_a2", "bd_b")) {
            sql("CREATE DATABASE " + bd);
        }
    }

    @AfterAll
    static void parar() {
        jedis.close();
        valkey.stop();
        pg.stop();
    }

    @BeforeEach
    void definir() throws SQLException {
        jedis.flushAll();
        sql("DELETE FROM go_definicion_pool");
        sql("DELETE FROM go_fuente");
        sql("DELETE FROM go_empresa");
        sql("INSERT INTO go_empresa VALUES ('empresa-a'), ('empresa-b')");
        for (String e : List.of("a", "b")) {
            sql("INSERT INTO go_fuente VALUES ('empresa-%s', 'principal', 'POSTGRESQL', '%s', %d, 'bd_%s', %d)"
                    .formatted(e, pg.getHost(), pg.getMappedPort(5432), e, e.equals("a") ? 3 : 1));
            sql("INSERT INTO go_definicion_pool VALUES ('d-%s', 'empresa-%s', 'principal', 'lectura', 'SET_ROLE', 'r', %d)"
                    .formatted(e, e, e.equals("a") ? 10 : 4));
        }
        var definiciones = new RepositorioDefinicionPoolValkey(new RepositorioDefinicionPoolJdbc(central()), jedis, K, "go:");
        fuente = new FuenteDatosMultiTenantHikari(definiciones,
                d -> new CredencialEfimera("postgres", "postgres".toCharArray(), "", Instant.now().plusSeconds(3600)),
                new PropagadorIdentidadPostgres(), 99, ModoTransporte.PLANO, null, null,
                new OpcionesCupo(new ControlCuposValkey(jedis, new LimitesDefinidos(definiciones), "go:"), Duration.ofMillis(500)));
    }

    @AfterEach
    void cerrar() {
        fuente.close();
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

    private static int sesiones(String bd) throws SQLException {
        try (Connection cx = central().getConnection()) {
            return Integer.parseInt(leer(cx, "SELECT count(*) FROM pg_stat_activity WHERE datname = '" + bd + "'"));
        }
    }

    private Connection abrir(String empresa) {
        Instant ahora = Instant.now();
        return fuente.getConnection(new Concesion("c", empresa, "lectura", "ana", ahora, ahora.plusSeconds(60)));
    }

    private static void esperar(Callable<Boolean> listo) throws Exception {
        long fin = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!listo.call()) {
            assertTrue(System.nanoTime() < fin, "el cambio no se aplicó en 20 s");
            Thread.sleep(200);
        }
    }

    private int hastaElLimite(String empresa) throws SQLException {
        List<Connection> abiertas = new ArrayList<>();
        try {
            while (true) {
                abiertas.add(abrir(empresa));
            }
        } catch (CupoAgotadoException e) {
            return abiertas.size();
        } finally {
            for (Connection c : abiertas) {
                c.close();
            }
        }
    }

    @Test
    void cada_empresa_usa_su_base_su_tamano_y_su_limite() throws Exception {
        try (Connection a = abrir("empresa-a"); Connection b = abrir("empresa-b")) {
            assertEquals("bd_a", leer(a, "SELECT current_database()"));
            assertEquals("bd_b", leer(b, "SELECT current_database()"));
        }
        assertEquals(10, fuente.maximoActual("empresa-a", "lectura"));
        assertEquals(4, fuente.maximoActual("empresa-b", "lectura"));
        assertEquals(3, hastaElLimite("empresa-a"));
        assertEquals(1, hastaElLimite("empresa-b"));
        assertThrows(NoSuchElementException.class, () -> abrir("empresa-z"));
    }

    @Test
    void el_limite_del_servidor_se_define_en_el_centro() throws Exception {
        sql("INSERT INTO go_servidor VALUES ('POSTGRESQL', 'bd.interna', 5432, 7)");
        var limites = new LimitesDefinidos(new RepositorioDefinicionPoolValkey(
                new RepositorioDefinicionPoolJdbc(central()), jedis, K, "srv:"));
        assertEquals(7, limites.applyAsLong(Fuentes.ambitoServidor("POSTGRESQL", "BD.interna", 5432)));
        assertThrows(IllegalStateException.class,
                () -> limites.applyAsLong(Fuentes.ambitoServidor("POSTGRESQL", "otro", 5432)), "sin definir, no se abre");
    }

    @Test
    void el_tamano_y_el_limite_se_cambian_en_caliente() throws Exception {
        assertEquals(1, hastaElLimite("empresa-b"));
        sql("UPDATE go_definicion_pool SET tamano = 6 WHERE empresa = 'empresa-b'");
        sql("UPDATE go_fuente SET limite_conexiones = 2 WHERE empresa = 'empresa-b'");
        esperar(() -> fuente.maximoActual("empresa-b", "lectura") == 6);
        esperar(() -> hastaElLimite("empresa-b") == 2);
    }

    @Test
    void si_cambia_la_base_se_pasa_a_un_pool_nuevo_sin_cortar_lo_que_esta_en_curso() throws Exception {
        try (Connection enCurso = abrir("empresa-a")) {
            sql("UPDATE go_fuente SET base_datos = 'bd_a2' WHERE empresa = 'empresa-a'");
            esperar(() -> {
                try (Connection c = abrir("empresa-a")) {
                    return leer(c, "SELECT current_database()").equals("bd_a2");
                }
            });
            assertEquals("bd_a", leer(enCurso, "SELECT current_database()"));
        }
        esperar(() -> sesiones("bd_a") == 0);
    }

    @Test
    void al_desactivar_la_empresa_no_se_presta_mas_y_no_quedan_conexiones() throws Exception {
        try (Connection enCurso = abrir("empresa-a")) {
            sql("UPDATE go_empresa SET activa = false WHERE empresa = 'empresa-a'");
            esperar(() -> {
                try (Connection c = abrir("empresa-a")) {
                    return false;
                } catch (NoSuchElementException e) {
                    return true;
                }
            });
            assertEquals("1", leer(enCurso, "SELECT 1"));
        }
        esperar(() -> sesiones("bd_a") == 0);
        abrir("empresa-b").close();
    }

    @Test
    void con_el_plano_de_control_caido_lo_abierto_sigue_sirviendo() throws Exception {
        abrir("empresa-a").close();
        sql("ALTER TABLE go_definicion_pool RENAME TO fuera");
        try {
            Thread.sleep(11_000); // vence la caché y se intenta releer
            try (Connection c = abrir("empresa-a")) {
                assertEquals("bd_a", leer(c, "SELECT current_database()"));
            }
        } finally {
            sql("ALTER TABLE fuera RENAME TO go_definicion_pool");
        }
    }
}
