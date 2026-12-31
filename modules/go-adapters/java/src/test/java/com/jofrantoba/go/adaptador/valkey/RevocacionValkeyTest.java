package com.jofrantoba.go.adaptador.valkey;

import com.jofrantoba.go.cp.proceso.ProcesoConcesion;
import com.jofrantoba.go.cp.proceso.ResultadoEmision;
import com.jofrantoba.go.cp.proceso.RevocarAcceso;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import redis.clients.jedis.JedisPooled;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * T1 · Revocación efectiva contra Valkey real (Testcontainers): kill switch por
 * usuario/empresa con propagación medida (&lt; 5 s, GO-18) y fail-closed.
 */
class RevocacionValkeyTest {

    private static final byte[] K_INDEX = "indice-lab-32-bytes-xxxxxxxxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final byte[] K_SEAL = "sello-lab-32-bytes-aes256-xxxxxx".getBytes(StandardCharsets.UTF_8);

    private static GenericContainer<?> valkey;
    private static JedisPooled jedis;
    private static RegistroConcesionValkey registro;
    private static ListaRevocacionValkey revocaciones;

    @BeforeAll
    static void arriba() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        valkey = new GenericContainer<>(DockerImageName.parse("valkey/valkey:8.1-alpine")).withExposedPorts(6379);
        valkey.start();
        jedis = new JedisPooled(valkey.getHost(), valkey.getMappedPort(6379));
        registro = new RegistroConcesionValkey(jedis, K_INDEX, K_SEAL, "go:concesion:");
        revocaciones = new ListaRevocacionValkey(jedis, "go:revoc:");
    }

    @AfterAll
    static void abajo() {
        if (jedis != null) jedis.close();
        if (valkey != null) valkey.stop();
    }

    @Test
    void revocar_usuario_propaga_y_deniega_en_menos_de_5s() {
        var proceso = new ProcesoConcesion(registro, revocaciones);
        ResultadoEmision r = proceso.emitir("empresa-a", "lectura", "ana@empresa-a", Duration.ofMinutes(30));
        assertTrue(proceso.resolver(r.tokenOpaco()).isPresent(), "vigente antes de revocar");

        long t0 = System.nanoTime();
        new RevocarAcceso(revocaciones).revocarUsuario("empresa-a", "ana@empresa-a");
        boolean denegada = proceso.resolver(r.tokenOpaco()).isEmpty();
        long ms = (System.nanoTime() - t0) / 1_000_000;

        assertTrue(denegada, "revocación efectiva (fail-closed)");
        assertTrue(ms < 5000, "propagación < 5 s (fue " + ms + " ms)");
    }

    @Test
    void revocar_empresa_corta_a_todos() {
        var proceso = new ProcesoConcesion(registro, revocaciones);
        ResultadoEmision c = proceso.emitir("empresa-b", "lectura", "carla", Duration.ofMinutes(30));
        ResultadoEmision d = proceso.emitir("empresa-b", "lectura", "diego", Duration.ofMinutes(30));
        assertTrue(proceso.resolver(c.tokenOpaco()).isPresent());

        new RevocarAcceso(revocaciones).revocarEmpresa("empresa-b");

        assertTrue(proceso.resolver(c.tokenOpaco()).isEmpty());
        assertTrue(proceso.resolver(d.tokenOpaco()).isEmpty());
    }

    @Test
    void el_corte_es_monotono() {
        Instant t = Instant.parse("2027-01-01T00:00:00Z");
        revocaciones.revocarUsuario("empresa-c", "eva", t);
        revocaciones.revocarUsuario("empresa-c", "eva", t.minusSeconds(3600)); // más antiguo: no baja
        assertTrue(revocaciones.revocadoUsuario("empresa-c", "eva").orElseThrow().equals(t));
    }
}
