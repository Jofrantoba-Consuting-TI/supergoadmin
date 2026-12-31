package com.jofrantoba.go.cp;

import com.jofrantoba.go.contracts.dto.CredencialEnUso;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.TerminadorSesiones;
import com.jofrantoba.go.cp.adaptador.RegistroGeneracionEnMemoria;
import com.jofrantoba.go.cp.proceso.DescriptorNoEncontradoException;
import com.jofrantoba.go.cp.proceso.ProgramadorRotacion;
import com.jofrantoba.go.cp.proceso.ResultadoRotacion;
import com.jofrantoba.go.cp.proceso.RotarCredenciales;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Decisiones de la rotación, sin infraestructura: qué espera, qué corta y cuándo es completa. */
class RotarCredencialesTest {

    private static final Descriptor D = new Descriptor("d", "e", "r", "POSTGRESQL", "h", 1, "bd", "SET_ROLE", "x");

    private final RegistroGeneracionEnMemoria registro = new RegistroGeneracionEnMemoria();
    private final List<String> orden = new ArrayList<>();
    private final Map<String, Integer> sesiones = new HashMap<>();
    private boolean inmortales;

    private final TerminadorSesiones terminador = new TerminadorSesiones() {
        @Override
        public int terminar(Descriptor d, String usuario) {
            orden.add("terminar " + usuario);
            if (!inmortales) {
                sesiones.remove(usuario);
            }
            return contar(d, usuario);
        }

        @Override
        public int contar(Descriptor d, String usuario) {
            return sesiones.getOrDefault(usuario, 0);
        }

        @Override
        public int terminarHuerfanas(Descriptor d) {
            return 0;
        }
    };

    @Test
    void si_la_base_cambio_de_servidor_no_da_por_cerrada_la_conexion_anterior() {
        var vieja = new CredencialEnUso("1", "e", "r", 0, "u1", "l1", "rep", "POSTGRESQL://anterior:1/bd");
        assertTrue(registro.registrar(vieja));
        var r = rotacion(Duration.ZERO).rotar("e", "r");
        assertFalse(r.completa(), r.toString());
        assertEquals(1, r.restantes());
        assertTrue(r.errores().get(0).contains("anterior"), r.toString());
        assertEquals(List.of(), orden, "ni corta en la base nueva ni revoca");
        assertEquals(List.of(vieja), registro.anteriores("e", "r", r.generacion()));

        assertTrue(registro.registrar(new CredencialEnUso("2", "e", "r", r.generacion(), "u2", "l2", "rep", D.destino())));
        registro.retirar(vieja);
        assertTrue(rotacion(Duration.ZERO).rotar("e", "r").completa());
        assertEquals(List.of("terminar u2", "revocar l2"), orden);
    }

    private RotarCredenciales rotacion(Duration limite) {
        return new RotarCredenciales(registro, (e, r) -> e.equals("e") ? Optional.of(D) : Optional.empty(),
                lease -> orden.add("revocar " + lease), terminador, null, limite);
    }

    private CredencialEnUso abierta(String usuario, String lease) {
        CredencialEnUso u = new CredencialEnUso("id-" + usuario, "e", "r", registro.actual("e", "r"), usuario, lease, "rep");
        assertTrue(registro.registrar(u));
        sesiones.put(usuario, 1);
        return u;
    }

    @Test
    void espera_el_drenaje_y_no_corta_lo_que_se_devuelve_a_tiempo() {
        CredencialEnUso u = abierta("u1", "l1");
        CompletableFuture.runAsync(() -> {
            sesiones.remove("u1");
            registro.retirar(u);
        }, CompletableFuture.delayedExecutor(300, TimeUnit.MILLISECONDS));

        ResultadoRotacion r = rotacion(Duration.ofSeconds(10)).rotar("e", "r");

        assertTrue(r.completa(), r.toString());
        assertEquals(1, r.previas());
        assertEquals(0, r.forzadas());
        assertTrue(orden.isEmpty(), "no debió cortar nada: " + orden);
    }

    @Test
    void vencido_el_limite_corta_la_sesion_antes_de_revocar() {
        abierta("u1", "l1");
        ResultadoRotacion r = rotacion(Duration.ofMillis(200)).rotar("e", "r");
        assertTrue(r.completa(), r.toString());
        assertEquals(1, r.forzadas());
        assertEquals(List.of("terminar u1", "revocar l1"), orden);
    }

    @Test
    void la_emergencia_no_espera() {
        abierta("u1", "l1");
        long t0 = System.nanoTime();
        assertTrue(rotacion(Duration.ofMinutes(5)).rotarEmergencia("e", "r").completa());
        assertTrue(System.nanoTime() - t0 < Duration.ofSeconds(5).toNanos(), "no debe esperar el drenaje");
    }

    @Test
    void si_queda_una_sesion_viva_no_es_completa_y_la_siguiente_rotacion_la_reintenta() {
        abierta("u1", "l1");
        inmortales = true;
        ResultadoRotacion r = rotacion(Duration.ZERO).rotar("e", "r");
        assertFalse(r.completa());
        assertTrue(r.restantes() > 0);

        inmortales = false;
        assertTrue(rotacion(Duration.ZERO).rotar("e", "r").completa());
    }

    @Test
    void no_corta_un_usuario_estatico_compartido_y_lo_informa() {
        abierta("compartido", "");
        ResultadoRotacion r = rotacion(Duration.ZERO).rotar("e", "r");
        assertFalse(r.completa());
        assertTrue(orden.isEmpty(), "cortarlo tumbaría también la generación nueva");
    }

    @Test
    void sin_forzar_vuelve_enseguida_sin_cortar_y_despues_se_puede_forzar() {
        CredencialEnUso u1 = abierta("u1", "l1");
        abierta("u2", "l2");
        RotarCredenciales rot = rotacion(null); // null: la política por defecto es no forzar
        ResultadoRotacion r = rot.rotar("e", "r");
        assertTrue(r.enDrenaje() && !r.completa(), r.toString());
        assertEquals(2, r.restantes(), "cada conexión se cuenta una vez");
        assertTrue(orden.isEmpty());
        assertEquals(0, registro.cierreExigido("e", "r"));

        sesiones.remove("u1"); // una termina sola
        registro.retirar(u1);
        assertEquals(1, rot.estado("e", "r").restantes());

        ResultadoRotacion f = rot.forzarCierre("e", "r");
        assertTrue(f.completa(), f.toString());
        assertEquals(1, f.forzadas());
        assertEquals(List.of("terminar u2", "revocar l2"), orden);
        assertEquals(r.generacion(), f.generacion(), "forzar no abre otra generación");
        assertEquals(r.generacion(), registro.cierreExigido("e", "r"));
        assertTrue(rot.estado("e", "r").completa());
    }

    @Test
    void forzar_no_toca_las_conexiones_vigentes() {
        abierta("vigente", "l1");
        assertTrue(rotacion(null).forzarCierre("e", "r").completa());
        assertTrue(orden.isEmpty());
        assertEquals(1, sesiones.get("vigente"));
    }

    @Test
    void el_limite_se_puede_elegir_en_cada_rotacion() {
        abierta("u1", "l1");
        assertEquals(1, rotacion(null).rotar("e", "r", Duration.ofMillis(100)).forzadas());
    }

    @Test
    void una_estatica_la_cierra_su_replica_al_recibir_la_orden() {
        CredencialEnUso u = abierta("compartido", "");
        Thread replica = Thread.ofPlatform().daemon().start(() -> {
            while (registro.cierreExigido("e", "r") <= u.generacion()) {
                Thread.onSpinWait();
            }
            registro.retirar(u);
        });
        ResultadoRotacion r = rotacion(Duration.ZERO).rotar("e", "r");
        assertTrue(r.completa() && !replica.isAlive(), r.toString());
        assertEquals(1, r.forzadas());
        assertTrue(orden.isEmpty());
    }

    @Test
    void tras_avanzar_no_entra_una_credencial_de_la_generacion_anterior() {
        long vieja = registro.actual("e", "r");
        registro.avanzar("e", "r");
        assertFalse(registro.registrar(new CredencialEnUso("x", "e", "r", vieja, "u", "l", "rep")));
    }

    @Test
    void sin_descriptor_no_rota() {
        assertThrows(DescriptorNoEncontradoException.class, () -> rotacion(Duration.ZERO).rotar("otra", "r"));
        assertEquals(0, registro.actual("otra", "r"));
    }

    @Test
    void la_programada_repite_y_dos_replicas_no_rotan_a_la_vez() throws Exception {
        AtomicInteger rotaciones = new AtomicInteger();
        CountDownLatch dos = new CountDownLatch(2);
        RotarCredenciales rot = rotacion(Duration.ZERO);
        long t0 = System.nanoTime();
        try (ProgramadorRotacion a = programador(rot, rotaciones, dos);
             ProgramadorRotacion b = programador(rot, rotaciones, dos)) {
            a.programar("e", "r", Duration.ofMillis(500));
            b.programar("e", "r", Duration.ofMillis(500));
            assertTrue(dos.await(10, TimeUnit.SECONDS), "debe repetirse");
        }
        long periodos = Duration.ofNanos(System.nanoTime() - t0).toMillis() / 400 + 1; // 400 ms = turno
        assertTrue(rotaciones.get() <= periodos, rotaciones + " rotaciones en " + periodos + " turnos");
    }

    private ProgramadorRotacion programador(RotarCredenciales rot, AtomicInteger n, CountDownLatch l) {
        return new ProgramadorRotacion(rot, registro, (acta, fallo) -> {
            n.incrementAndGet();
            l.countDown();
            throw new IllegalStateException("un aviso que falla no detiene la programación");
        });
    }
}
