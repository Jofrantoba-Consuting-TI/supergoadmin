package com.jofrantoba.go.cp;

import com.jofrantoba.go.contracts.dto.EventoAuditoria;
import com.jofrantoba.go.cp.adaptador.ListaRevocacionEnMemoria;
import com.jofrantoba.go.cp.adaptador.PublicadorAuditoriaEnMemoria;
import com.jofrantoba.go.cp.adaptador.RegistroConcesionCifradoEnMemoria;
import com.jofrantoba.go.cp.proceso.ProcesoAuditoria;
import com.jofrantoba.go.cp.proceso.ProcesoConcesion;
import com.jofrantoba.go.cp.proceso.ResultadoEmision;
import com.jofrantoba.go.cp.proceso.RevocarAcceso;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** T1 · RevocarAcceso — kill switch por usuario/empresa (época), fail-closed y auditado. */
class RevocarAccesoTest {

    private static final byte[] K_INDEX = "indice-lab-32-bytes-xxxxxxxxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final byte[] K_SEAL = "sello-lab-32-bytes-aes256-xxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final byte[] K_AUDIT = "clave-cadena-lab-32-bytes-xxxxxx".getBytes(StandardCharsets.UTF_8);

    private final Instant base = Instant.now();

    private ProcesoConcesion emisorEn(RegistroConcesionCifradoEnMemoria reg, ListaRevocacionEnMemoria revoc, Instant t) {
        return new ProcesoConcesion(reg, revoc, Clock.fixed(t, ZoneOffset.UTC));
    }

    @Test
    void revocar_usuario_corta_solo_sus_concesiones() {
        var reg = new RegistroConcesionCifradoEnMemoria(K_INDEX, K_SEAL);
        var revoc = new ListaRevocacionEnMemoria();

        ResultadoEmision ana = emisorEn(reg, revoc, base).emitir("empresa-a", "lectura", "ana", Duration.ofMinutes(30));
        ResultadoEmision bruno = emisorEn(reg, revoc, base).emitir("empresa-a", "lectura", "bruno", Duration.ofMinutes(30));

        var resolvedor = new ProcesoConcesion(reg, revoc); // reloj real
        assertTrue(resolvedor.resolver(ana.tokenOpaco()).isPresent());

        new RevocarAcceso(revoc, null, Clock.fixed(base.plusSeconds(1), ZoneOffset.UTC))
                .revocarUsuario("empresa-a", "ana");

        assertTrue(resolvedor.resolver(ana.tokenOpaco()).isEmpty(), "ana revocada");
        assertTrue(resolvedor.resolver(bruno.tokenOpaco()).isPresent(), "bruno intacto");
    }

    @Test
    void revocar_empresa_corta_todas() {
        var reg = new RegistroConcesionCifradoEnMemoria(K_INDEX, K_SEAL);
        var revoc = new ListaRevocacionEnMemoria();

        ResultadoEmision ana = emisorEn(reg, revoc, base).emitir("empresa-a", "lectura", "ana", Duration.ofMinutes(30));
        ResultadoEmision bruno = emisorEn(reg, revoc, base).emitir("empresa-a", "lectura", "bruno", Duration.ofMinutes(30));

        new RevocarAcceso(revoc, null, Clock.fixed(base.plusSeconds(1), ZoneOffset.UTC))
                .revocarEmpresa("empresa-a");

        var resolvedor = new ProcesoConcesion(reg, revoc);
        assertTrue(resolvedor.resolver(ana.tokenOpaco()).isEmpty());
        assertTrue(resolvedor.resolver(bruno.tokenOpaco()).isEmpty());
    }

    @Test
    void concesion_emitida_despues_de_revocar_sigue_viva() {
        var reg = new RegistroConcesionCifradoEnMemoria(K_INDEX, K_SEAL);
        var revoc = new ListaRevocacionEnMemoria();

        new RevocarAcceso(revoc, null, Clock.fixed(base, ZoneOffset.UTC)).revocarUsuario("empresa-a", "ana");

        // Emitida DESPUÉS del corte → no revocada (semántica de época).
        ResultadoEmision nueva = emisorEn(reg, revoc, base.plusSeconds(60))
                .emitir("empresa-a", "lectura", "ana", Duration.ofMinutes(30));

        assertTrue(new ProcesoConcesion(reg, revoc).resolver(nueva.tokenOpaco()).isPresent());
    }

    @Test
    void revocacion_queda_auditada() {
        var revoc = new ListaRevocacionEnMemoria();
        var pub = new PublicadorAuditoriaEnMemoria();
        var auditoria = new ProcesoAuditoria(pub, K_AUDIT);

        new RevocarAcceso(revoc, auditoria).revocarUsuario("empresa-a", "ana");

        assertEquals(1, pub.eventos().size());
        EventoAuditoria ev = pub.eventos().get(0);
        assertEquals("REVOCAR_USUARIO", ev.accion());
        assertEquals("ana", ev.usuarioFinal());
        assertFalse(ev.hash().isBlank());
    }
}
