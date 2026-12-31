package com.jofrantoba.go.adaptador.valkey;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.cp.proceso.ProcesoConcesion;
import com.jofrantoba.go.cp.proceso.ResultadoEmision;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import redis.clients.jedis.JedisPooled;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * G4 · Prueba de <b>carga/concurrencia</b> del flujo emitir+resolver contra <b>Valkey real</b>
 * (Testcontainers). Mide throughput y percentiles con los round-trips de red reales y verifica
 * que no hay cruce entre concesiones bajo concurrencia. Se auto-aborta sin Docker.
 */
class CargaValkeyTest {

    private static final byte[] K_INDEX = "indice-lab-32-bytes-xxxxxxxxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final byte[] K_SEAL = "sello-lab-32-bytes-aes256-xxxxxx".getBytes(StandardCharsets.UTF_8);

    private static GenericContainer<?> valkey;
    private static JedisPooled jedis;
    private static RegistroConcesionValkey registro;

    @BeforeAll
    static void arriba() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        valkey = new GenericContainer<>(DockerImageName.parse("valkey/valkey:8.1-alpine")).withExposedPorts(6379);
        valkey.start();
        jedis = new JedisPooled(valkey.getHost(), valkey.getMappedPort(6379)); // pool thread-safe
        registro = new RegistroConcesionValkey(jedis, K_INDEX, K_SEAL, "go:concesion:");
    }

    @AfterAll
    static void abajo() {
        if (jedis != null) jedis.close();
        if (valkey != null) valkey.stop();
    }

    @Test
    void carga_concurrente_emitir_resolver_sin_cruce() throws Exception {
        var proceso = new ProcesoConcesion(registro);
        int hilos = Math.min(8, Math.max(2, Runtime.getRuntime().availableProcessors()));
        int porHilo = 400;
        int total = hilos * porHilo;

        // Calentamiento.
        for (int i = 0; i < 200; i++) {
            ResultadoEmision r = proceso.emitir("empresa-a", "lectura", "warm" + i, Duration.ofMinutes(30));
            proceso.resolver(r.tokenOpaco());
        }

        ExecutorService pool = Executors.newFixedThreadPool(hilos);
        AtomicInteger correctas = new AtomicInteger();
        long[][] lat = new long[hilos][porHilo];

        long t0 = System.nanoTime();
        Future<?>[] fs = new Future<?>[hilos];
        for (int h = 0; h < hilos; h++) {
            final int hh = h;
            fs[h] = pool.submit(() -> {
                for (int i = 0; i < porHilo; i++) {
                    String usuario = "u" + hh + "-" + i;
                    long a = System.nanoTime();
                    ResultadoEmision r = proceso.emitir("empresa-" + hh, "lectura", usuario, Duration.ofMinutes(30));
                    Optional<Concesion> c = proceso.resolver(r.tokenOpaco());
                    lat[hh][i] = System.nanoTime() - a;
                    if (c.isPresent() && c.get().usuarioFinal().equals(usuario)) {
                        correctas.incrementAndGet();
                    }
                }
            });
        }
        for (Future<?> f : fs) f.get();
        long totalNs = System.nanoTime() - t0;
        pool.shutdown();

        long[] todas = new long[total];
        for (int h = 0, k = 0; h < hilos; h++) for (int i = 0; i < porHilo; i++) todas[k++] = lat[h][i];
        java.util.Arrays.sort(todas);
        double opsPorSeg = total / (totalNs / 1_000_000_000.0);

        System.out.printf(
                "%n[GO-PERF] VALKEY carga %-8s n=%d  throughput=%,.0f op/s  p50=%.3f ms  p95=%.3f ms  p99=%.3f ms  max=%.3f ms%n",
                hilos + " hilos", total, opsPorSeg,
                ms(percentil(todas, 50)), ms(percentil(todas, 95)), ms(percentil(todas, 99)), ms(todas[total - 1]));

        assertEquals(total, correctas.get(), "cada concesión resuelve con su propio usuario (sin cruce entre tenants)");
        assertTrue(opsPorSeg > 50, "throughput agregado contra Valkey real > 50 op/s (fue " + (long) opsPorSeg + ")");
    }

    private static long percentil(long[] ordenado, int p) {
        int idx = (int) Math.ceil(p / 100.0 * ordenado.length) - 1;
        return ordenado[Math.max(0, Math.min(idx, ordenado.length - 1))];
    }

    private static double ms(long ns) {
        return ns / 1_000_000.0;
    }
}
