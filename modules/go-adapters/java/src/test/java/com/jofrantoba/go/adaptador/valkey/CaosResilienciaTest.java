package com.jofrantoba.go.adaptador.valkey;

import com.github.dockerjava.api.DockerClient;
import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.cp.proceso.ProcesoConcesion;
import com.jofrantoba.go.cp.proceso.ResultadoEmision;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.JedisPooled;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * G4 · Caos/resiliencia <b>real</b>: se <b>congela</b> el contenedor <b>Valkey</b> a media operación
 * (no un doble que lanza — el servidor de verdad deja de responder) y se verifica que el broker:
 * <ol>
 *   <li>mientras Valkey no responde <b>nunca concede</b> y <b>no puede emitir</b> (fail-closed);</li>
 *   <li>al <b>reanudar</b> Valkey, el flujo vuelve a operar (recuperación).</li>
 * </ol>
 * Se usa <b>pause/unpause</b> (no stop/start): congela el proceso conservando el binding de
 * puerto, así la recuperación no depende de reasignación de puertos. Timeouts de Jedis cortos
 * para que «no responde» falle rápido (no cuelga). Se auto-aborta sin Docker.
 */
class CaosResilienciaTest {

    private static final byte[] K_INDEX = "indice-lab-32-bytes-xxxxxxxxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final byte[] K_SEAL = "sello-lab-32-bytes-aes256-xxxxxx".getBytes(StandardCharsets.UTF_8);

    private static GenericContainer<?> valkey;
    private static JedisPooled jedis;
    private static RegistroConcesionValkey registro;
    private static DockerClient docker;
    private static String contenedorId;

    @BeforeAll
    static void arriba() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        valkey = new GenericContainer<>(DockerImageName.parse("valkey/valkey:8.1-alpine")).withExposedPorts(6379);
        valkey.start();
        docker = DockerClientFactory.instance().client();
        contenedorId = valkey.getContainerId();
        // Timeouts cortos: cuando Valkey esté caído, el fallo es inmediato (no cuelga el test).
        var cfg = DefaultJedisClientConfig.builder()
                .connectionTimeoutMillis(1500).socketTimeoutMillis(1500).build();
        jedis = new JedisPooled(new HostAndPort(valkey.getHost(), valkey.getMappedPort(6379)), cfg);
        registro = new RegistroConcesionValkey(jedis, K_INDEX, K_SEAL, "go:concesion:");
    }

    @AfterAll
    static void abajo() {
        // Best-effort: reanuda el contenedor para que Testcontainers pueda limpiarlo.
        try { docker.unpauseContainerCmd(contenedorId).exec(); } catch (RuntimeException ignorado) { }
        if (jedis != null) jedis.close();
        if (valkey != null) valkey.stop();
    }

    private static boolean concedeAcceso(ProcesoConcesion proceso, String token) {
        try {
            Optional<Concesion> c = proceso.resolver(token);
            return c.isPresent();
        } catch (RuntimeException falloInfra) {
            return false; // fail-closed: el fallo de infra NO concede
        }
    }

    @Test
    void caida_de_valkey_a_media_operacion_es_fail_closed_y_recupera() throws InterruptedException {
        var proceso = new ProcesoConcesion(registro);

        // 1) SANO: emite y resuelve contra Valkey vivo.
        ResultadoEmision r = proceso.emitir("empresa-a", "lectura", "ana@empresa-a", Duration.ofMinutes(30));
        assertTrue(concedeAcceso(proceso, r.tokenOpaco()), "con Valkey vivo debe conceder");

        // 2) CAOS: congelar Valkey (deja de responder, conserva el puerto).
        docker.pauseContainerCmd(contenedorId).exec();

        //    Fail-closed: ni concede una concesión previa ni puede emitir una nueva.
        assertFalse(concedeAcceso(proceso, r.tokenOpaco()),
                "Valkey sin responder → no concede (fail-closed)");
        assertThrows(RuntimeException.class,
                () -> proceso.emitir("empresa-a", "lectura", "bob", Duration.ofMinutes(30)),
                "Valkey sin responder → no se puede emitir (no abre ante el fallo)");

        // 3) RECUPERACIÓN: reanudar Valkey y esperar a que el flujo vuelva a operar.
        docker.unpauseContainerCmd(contenedorId).exec();
        assertTrue(esperaRecuperacion(proceso), "tras reanudar Valkey, el flujo vuelve a operar");
    }

    /** Reintenta emitir+resolver una concesión nueva hasta que Valkey vuelve a aceptar (máx ~10 s). */
    private static boolean esperaRecuperacion(ProcesoConcesion proceso) throws InterruptedException {
        for (int intento = 0; intento < 20; intento++) {
            try {
                ResultadoEmision nueva = proceso.emitir("empresa-a", "lectura", "post-caos", Duration.ofMinutes(5));
                if (proceso.resolver(nueva.tokenOpaco()).isPresent()) {
                    return true;
                }
            } catch (RuntimeException aun) {
                // Valkey todavía no acepta conexiones; reintentar.
            }
            Thread.sleep(500);
        }
        return false;
    }
}
