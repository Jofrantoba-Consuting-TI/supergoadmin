package com.jofrantoba.go.sdk;

import com.jofrantoba.go.contracts.dto.Autorizacion;
import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.cp.adaptador.ListaRevocacionEnMemoria;
import com.jofrantoba.go.cp.adaptador.RegistroConcesionCifradoEnMemoria;
import com.jofrantoba.go.cp.adaptador.RepositorioPoliticaEnMemoria;
import com.jofrantoba.go.cp.proceso.AccesoDenegadoException;
import com.jofrantoba.go.cp.proceso.AutorizarOperacion;
import com.jofrantoba.go.cp.proceso.ProcesoConcesion;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Lo que el SDK hace con la respuesta del plano de control. Paridad con SesionGobernadaTests de .NET. */
class SesionGobernadaTest {

    private static final byte[] K = "clave-lab-de-32-bytes-xxxxxxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final Duration TTL = Duration.ofMinutes(15);

    private final List<Concesion> abiertas = new CopyOnWriteArrayList<>();
    private final AtomicInteger consultas = new AtomicInteger();
    private volatile boolean caido;
    private volatile String fuente = "bd-7";
    private volatile Instant concesionExpira = Instant.now().plusSeconds(3600);
    private volatile Duration vigencia = Duration.ofMinutes(1);

    private ClienteGo.Builder constructor() {
        return ClienteGo.builder()
                .concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K), new ListaRevocacionEnMemoria()))
                .fuente(c -> {
                    abiertas.add(c);
                    return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{Connection.class},
                            (p, m, a) -> m.getReturnType() == boolean.class ? true : null);
                })
                .vigilarSesiones(Duration.ofMillis(50))
                .gobierno(l -> {
                    consultas.incrementAndGet();
                    if (caido) {
                        throw new IllegalStateException("sin plano de control");
                    }
                    return l.stream().map(a -> Optional.of(new Autorizacion("g1", "app/api", "prod", fuente, Set.of("VER"), 1,
                            concesionExpira, vigencia))).toList();
                });
    }

    private static SesionGo abrir(ClienteGo go) {
        return go.abrirSesion("e", "pagos", "lectura", "ana", TTL);
    }

    @Test
    void usa_la_base_que_indica_el_plano_de_control_y_no_dura_mas_que_la_concesion() {
        concesionExpira = Instant.now().plusSeconds(60);
        try (ClienteGo go = constructor().construir(); SesionGo s = abrir(go)) {
            assertEquals("bd-7", abiertas.getFirst().fuente());
            assertFalse(s.concesion().expiraEn().isAfter(concesionExpira.plusSeconds(1)));
            assertTrue(s.permite("VER"));
            assertFalse(s.permite("BORRAR"));
        }
        concesionExpira = Instant.now().minusSeconds(1);
        try (ClienteGo go = constructor().construir()) {
            assertThrows(AccesoDenegadoException.class, () -> abrir(go));
        }
        assertEquals(1, abiertas.size());
    }

    @Test
    void abrir_no_pregunta_cada_vez() {
        try (ClienteGo go = constructor().vigilarSesiones(Duration.ofMinutes(1)).construir()) {
            for (int i = 0; i < 20; i++) {
                abrir(go).close();
            }
        }
        assertEquals(1, consultas.get());
    }

    @Test
    void sin_respuesta_sirve_hasta_vencer_y_no_mas() throws Exception {
        vigencia = Duration.ofMillis(1500);
        try (ClienteGo go = constructor().construir()) {
            SesionGo s = abrir(go);
            caido = true;
            Thread.sleep(300);
            assertTrue(s.permite("VER"));
            Thread.sleep(1700);
            assertFalse(s.permite("VER"));
            assertThrows(IllegalStateException.class, () -> abrir(go), "no saber no es una negativa");
        }
    }

    @Test
    void si_cambia_la_base_se_corta_la_sesion() throws Exception {
        try (ClienteGo go = constructor().construir()) {
            SesionGo s = abrir(go);
            fuente = "bd-8";
            Thread.sleep(500);
            assertFalse(s.permite("VER"));
            abrir(go).close();
            assertEquals("bd-8", abiertas.getLast().fuente());
        }
    }

    @Test
    void la_politica_tiene_un_solo_origen() {
        assertThrows(IllegalStateException.class,
                () -> constructor().autorizador(new AutorizarOperacion(new RepositorioPoliticaEnMemoria())).construir());
        try (ClienteGo go = ClienteGo.builder().fuente(c -> null)
                .concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K))).construir()) {
            assertThrows(IllegalStateException.class, () -> go.abrirSesionMaquina("e", "pagos", "lectura", TTL));
        }
    }
}
