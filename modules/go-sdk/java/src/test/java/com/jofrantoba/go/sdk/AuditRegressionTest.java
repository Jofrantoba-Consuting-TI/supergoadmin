package com.jofrantoba.go.sdk;

import com.jofrantoba.go.contracts.dto.AmbitoAcceso;
import com.jofrantoba.go.contracts.dto.Autorizacion;
import com.jofrantoba.go.cp.adaptador.ListaRevocacionEnMemoria;
import com.jofrantoba.go.cp.adaptador.RegistroConcesionCifradoEnMemoria;
import com.jofrantoba.go.cp.proceso.AccesoDenegadoException;
import com.jofrantoba.go.cp.proceso.ProcesoConcesion;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regresiones de la auditoria tecnica v0.2: P0-03A (carrera de autorizacion) y P0-03B (corte fallido que se pierde).
 * Son de nivel unitario (sin infraestructura). Paridad con AuditRegressionTests de .NET.
 */
class AuditRegressionTest {

    /**
     * P0-03A: mientras una consulta {@code allow} sigue en vuelo, llega una denegacion mas nueva. Quien pregunto antes
     * de la denegacion recibe su respuesta, pero la respuesta tardia <b>no</b> debe reponer el permiso en el cache.
     */
    @Test
    void respuesta_antigua_no_debe_resucitar_autorizacion_denegada() throws Exception {
        var alcance = new AmbitoAcceso("tenant", "servicio", "lectura", false);
        var allowed = new Autorizacion("grant", "app/api", "prod", "bd", Set.of("VER"), 1,
                Instant.now().plusSeconds(300), Duration.ofSeconds(60));
        var solicitada = new CountDownLatch(1);
        var devolver = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var a = new Autorizaciones(l -> {
            if (calls.incrementAndGet() == 1) {
                solicitada.countDown();
                try {
                    if (!devolver.await(3, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("timeout");
                    }
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }
                return List.of(Optional.of(allowed)); // allow, pero llega DESPUES de la denegacion
            }
            return List.of(Optional.empty()); // denegacion concurrente (mas nueva)
        });
        try (ExecutorService p = Executors.newSingleThreadExecutor()) {
            Future<Autorizacion> f = p.submit(() -> a.exigir(alcance));
            assertTrue(solicitada.await(3, TimeUnit.SECONDS));
            try {
                assertThrows(AccesoDenegadoException.class, () -> a.exigir(alcance));
            } finally {
                devolver.countDown();
            }
            f.get(3, TimeUnit.SECONDS); // no debe lanzar: quien pregunto antes de la denegacion recibe su respuesta
            assertNull(a.vigente(alcance), "una respuesta anterior repuso un permiso ya denegado");
        }
    }

    /**
     * P0-03B: si el corte fisico (abort) de una sesion revocada falla, la sesion no debe desaparecer de la vigilancia;
     * el siguiente ciclo debe reintentar el corte.
     */
    @Test
    void si_el_corte_falla_debe_reintentarse() throws Exception {
        byte[] k = "clave-lab-de-32-bytes-xxxxxxxxxx".getBytes(StandardCharsets.UTF_8);
        var lista = new ListaRevocacionEnMemoria();
        var intentos = new AtomicInteger();
        var primero = new CountDownLatch(1);
        try (ClienteGo c = ClienteGo.builder()
                .concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(k, k), lista))
                .fuente(x -> (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{Connection.class},
                        (proxy, m, args) -> {
                            if (m.getName().equals("abort") && intentos.incrementAndGet() == 1) {
                                primero.countDown();
                                throw new SQLException("fallo de red", "08006"); // el primer corte falla
                            }
                            return m.getReturnType() == boolean.class ? false : null;
                        }))
                .vigilarSesiones(Duration.ofMillis(25))
                .construir();
             SesionGo s = c.abrirSesion("e", "lectura", "ana", Duration.ofSeconds(30))) {
            lista.revocarUsuario("e", "ana", Instant.now());
            assertTrue(primero.await(2, TimeUnit.SECONDS), "la vigilancia debe intentar cortar");
            Thread.sleep(250);
            assertTrue(intentos.get() >= 2,
                    "el corte fallo; intentos=" + intentos.get() + "; la sesion desaparecio de la vigilancia");
        }
    }
}
