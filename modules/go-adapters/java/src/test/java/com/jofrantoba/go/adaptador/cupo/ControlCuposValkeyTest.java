package com.jofrantoba.go.adaptador.cupo;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import redis.clients.jedis.JedisPooled;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * CR-G3-9 · Cupo <b>cluster-wide</b> sobre Valkey real: el tope es atómico aunque muchas
 * réplicas/hilos compitan a la vez (scripts Lua). Se auto-aborta sin Docker.
 */
class ControlCuposValkeyTest {

    private static GenericContainer<?> valkey;
    private static JedisPooled jedis;

    @BeforeAll
    static void arriba() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        valkey = new GenericContainer<>(DockerImageName.parse("valkey/valkey:8.1-alpine")).withExposedPorts(6379);
        valkey.start();
        jedis = new JedisPooled(valkey.getHost(), valkey.getMappedPort(6379));
    }

    @AfterAll
    static void abajo() {
        if (jedis != null) jedis.close();
        if (valkey != null) valkey.stop();
    }

    @Test
    void cupo_cluster_wide_es_atomico_bajo_concurrencia() throws Exception {
        var cupos = new ControlCuposValkey(jedis, 5, "go:");
        int hilos = 20;
        ExecutorService pool = Executors.newFixedThreadPool(hilos);
        AtomicInteger concedidos = new AtomicInteger();
        CountDownLatch salida = new CountDownLatch(1);

        Future<?>[] fs = new Future<?>[hilos];
        for (int i = 0; i < hilos; i++) {
            int n = i;
            fs[i] = pool.submit(() -> {
                try { salida.await(); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                if (cupos.adquirir("empresa-a", "pool-" + n % 4, "permiso-" + n)) {
                    concedidos.incrementAndGet();
                }
            });
        }
        salida.countDown(); // sueltan todos a la vez
        for (Future<?> f : fs) f.get();
        pool.shutdown();

        assertEquals(5, concedidos.get(), "exactamente el límite concede, pese a 20 hilos simultáneos");
        assertEquals(5, cupos.enUso("empresa-a"));
    }

    @Test
    void cumple_las_mismas_reglas_que_en_memoria() {
        CupoTest.ReglasCupo.respeta_el_limite_y_libera(new ControlCuposValkey(jedis, 3, "go:"), "limite", 250);
        CupoTest.ReglasCupo.reparte_entre_participantes(new ControlCuposValkey(jedis, 4, "go:"), "reparto");
    }

    @Test
    void los_permisos_de_una_replica_caida_vencen_y_los_renovados_no() throws Exception {
        var cupos = new ControlCuposValkey(jedis, 2, "go:", Duration.ofSeconds(1));
        assertTrue(cupos.adquirir("caida", "viva", "v"));
        assertTrue(cupos.adquirir("caida", "muerta", "m"));
        assertFalse(cupos.adquirir("caida", "nueva", "n"));
        for (int i = 0; i < 6; i++) {
            Thread.sleep(250);
            cupos.renovar("caida", "viva", List.of("v"));
        }
        assertEquals(1, cupos.enUso("caida"), "solo queda la réplica que renueva");
        assertTrue(cupos.adquirir("caida", "nueva", "n"));
    }

    @Test
    void si_valkey_pierde_los_datos_la_renovacion_los_repone() {
        var cupos = new ControlCuposValkey(jedis, 2, "go:");
        assertTrue(cupos.adquirir("perdida", "a", "1"));
        jedis.del("go:perdida:cupo");
        cupos.renovar("perdida", "a", List.of("1"));
        assertEquals(1, cupos.enUso("perdida"));
    }

    // P0-01/02 fencing: un participante relevado por la autoridad no reaparece ocupando lugares (LUA_RENOVAR no lo reanota).
    @Test
    void un_participante_relevado_no_toma_ni_renueva_pero_una_instancia_nueva_si() {
        var viejo = new ControlCuposValkey(jedis, 5, "go:");
        assertTrue(viejo.adquirir("relevo", "p1", "perm1"));

        viejo.fencer("relevo", "p1"); // la autoridad lo da por muerto

        assertFalse(viejo.adquirir("relevo", "p1", "perm2"), "un participante relevado no toma lugares");
        assertFalse(viejo.renovar("relevo", "p1", List.of("perm1")), "un participante relevado no renueva (sus permisos vencen)");

        var nuevo = new ControlCuposValkey(jedis, 5, "go:"); // instancia nueva del mismo participante: generación posterior
        assertTrue(nuevo.adquirir("relevo", "p1", "perm3"), "una instancia nueva, no relevada, sí toma lugares");
    }

    @Test
    void un_participante_relevado_no_abre_conexiones() {
        var cupos = new ControlCuposValkey(jedis, 5, "go:").reteniendoInciertos();
        cupos.declararLibroNuevo(); // evita la cuarentena de estreno en modo retención
        assertTrue(cupos.adquirir("relevo2", "p1", "perm1"));
        cupos.fencer("relevo2", "p1");
        var sesion = SesionBd.de("u", new com.jofrantoba.go.contracts.dto.Descriptor(
                "d", "relevo2", "lectura", "POSTGRESQL", "127.0.0.1", 5432, "bd", "SET_ROLE", "x"));
        assertThrows(IllegalStateException.class, () -> cupos.abriendo("relevo2", "p1", "perm1", sesion),
                "un participante relevado no debe abrir la conexión");
    }
}
