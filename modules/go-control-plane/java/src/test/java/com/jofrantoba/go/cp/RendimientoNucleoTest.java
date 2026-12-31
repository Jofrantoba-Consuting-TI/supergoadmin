package com.jofrantoba.go.cp;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.cp.adaptador.RegistroConcesionCifradoEnMemoria;
import com.jofrantoba.go.cp.proceso.ProcesoConcesion;
import com.jofrantoba.go.cp.proceso.ResultadoEmision;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * G4 · Banco de <b>rendimiento</b> del camino crítico del plano de control
 * (emitir + resolver concesión) sobre el registro cifrado real (AES-256-GCM + HMAC,
 * vía {@code go-crypto}). Mide throughput y percentiles p50/p95/p99 en un hilo y
 * bajo concurrencia, e impone un <b>piso conservador</b> como tripwire de regresión.
 *
 * <p>No depende de Docker: ejercita el núcleo CPU-bound (cripto + índice ciego + mapa).
 * Los números se imprimen (son el entregable); las aserciones son holgadas a propósito
 * para no ser frágiles en CI cargado — detectan una regresión grosera, no microvariación.
 */
class RendimientoNucleoTest {

    private static final byte[] K_INDEX = "indice-lab-32-bytes-xxxxxxxxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final byte[] K_SEAL = "sello-lab-32-bytes-aes256-xxxxxx".getBytes(StandardCharsets.UTF_8);

    private static final int CALENTAMIENTO = 5_000;
    private static final int MEDICION = 20_000;
    private static final Duration TTL = Duration.ofMinutes(30);

    @Test
    void baseline_un_hilo_throughput_y_percentiles() {
        var reg = new RegistroConcesionCifradoEnMemoria(K_INDEX, K_SEAL);
        var proceso = new ProcesoConcesion(reg);

        // Calentamiento (deja que el JIT compile el camino caliente).
        for (int i = 0; i < CALENTAMIENTO; i++) {
            ResultadoEmision r = proceso.emitir("empresa-a", "lectura", "ana@empresa-a", TTL);
            proceso.resolver(r.tokenOpaco());
        }

        long[] latencias = new long[MEDICION]; // ns por operación (emitir+resolver)
        long t0 = System.nanoTime();
        for (int i = 0; i < MEDICION; i++) {
            long a = System.nanoTime();
            ResultadoEmision r = proceso.emitir("empresa-a", "lectura", "ana@empresa-a", TTL);
            Optional<Concesion> c = proceso.resolver(r.tokenOpaco());
            latencias[i] = System.nanoTime() - a;
            assertTrue(c.isPresent(), "resolución correcta bajo medición");
        }
        long totalNs = System.nanoTime() - t0;

        double opsPorSeg = MEDICION / (totalNs / 1_000_000_000.0);
        imprimir("BASELINE 1 hilo", MEDICION, opsPorSeg, latencias);

        // Tripwire ultra-conservador: AES-GCM en memoria hace decenas de miles op/s;
        // 500 op/s sobrevive incluso a un CI muy lento. Si baja de ahí, algo se rompió.
        assertTrue(opsPorSeg > 500, "throughput base > 500 op/s (fue " + (long) opsPorSeg + ")");
    }

    @Test
    void concurrente_escala_y_es_correcto() throws Exception {
        var reg = new RegistroConcesionCifradoEnMemoria(K_INDEX, K_SEAL); // ConcurrentHashMap: thread-safe
        var proceso = new ProcesoConcesion(reg);

        int hilos = Math.max(2, Runtime.getRuntime().availableProcessors());
        int porHilo = MEDICION / hilos;

        // Calentamiento compartido.
        for (int i = 0; i < CALENTAMIENTO; i++) {
            ResultadoEmision r = proceso.emitir("empresa-a", "lectura", "u" + i, TTL);
            proceso.resolver(r.tokenOpaco());
        }

        ExecutorService pool = Executors.newFixedThreadPool(hilos);
        AtomicInteger correctas = new AtomicInteger();
        long[][] porHiloLat = new long[hilos][porHilo];

        long t0 = System.nanoTime();
        Future<?>[] fs = new Future<?>[hilos];
        for (int h = 0; h < hilos; h++) {
            final int hh = h;
            fs[h] = pool.submit(() -> {
                for (int i = 0; i < porHilo; i++) {
                    long a = System.nanoTime();
                    ResultadoEmision r = proceso.emitir("empresa-" + hh, "lectura", "u" + hh + "-" + i, TTL);
                    Optional<Concesion> c = proceso.resolver(r.tokenOpaco());
                    porHiloLat[hh][i] = System.nanoTime() - a;
                    if (c.isPresent() && c.get().usuarioFinal().equals("u" + hh + "-" + i)) {
                        correctas.incrementAndGet();
                    }
                }
            });
        }
        for (Future<?> f : fs) f.get();
        long totalNs = System.nanoTime() - t0;
        pool.shutdown();

        int total = hilos * porHilo;
        long[] todas = new long[total];
        for (int h = 0, k = 0; h < hilos; h++) for (int i = 0; i < porHilo; i++) todas[k++] = porHiloLat[h][i];

        double opsPorSeg = total / (totalNs / 1_000_000_000.0);
        imprimir("CONCURRENTE " + hilos + " hilos", total, opsPorSeg, todas);

        assertEquals(total, correctas.get(), "cada concesión resuelve con su propio usuario (sin cruce entre hilos/empresas)");
        assertTrue(opsPorSeg > 500, "throughput agregado > 500 op/s (fue " + (long) opsPorSeg + ")");
    }

    // --- utilidades de medición ---

    private static void imprimir(String etiqueta, int n, double opsPorSeg, long[] latenciasNs) {
        long[] s = latenciasNs.clone();
        java.util.Arrays.sort(s);
        System.out.printf(
                "%n[GO-PERF] %-22s n=%d  throughput=%,.0f op/s  p50=%.3f ms  p95=%.3f ms  p99=%.3f ms  max=%.3f ms%n",
                etiqueta, n, opsPorSeg,
                ms(percentil(s, 50)), ms(percentil(s, 95)), ms(percentil(s, 99)), ms(s[s.length - 1]));
    }

    private static long percentil(long[] ordenado, int p) {
        int idx = (int) Math.ceil(p / 100.0 * ordenado.length) - 1;
        return ordenado[Math.max(0, Math.min(idx, ordenado.length - 1))];
    }

    private static double ms(long ns) {
        return ns / 1_000_000.0;
    }
}
