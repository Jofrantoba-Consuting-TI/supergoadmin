package com.jofrantoba.go.cp;

import com.jofrantoba.go.contracts.dto.EventoAuditoria;
import com.jofrantoba.go.cp.adaptador.PublicadorAuditoriaEnMemoria;
import com.jofrantoba.go.cp.proceso.ProcesoAuditoria;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** S4 · PublicarAuditoría — cadena encadenada por HMAC, tamper-evident. */
class PublicarAuditoriaTest {

    private static final byte[] CLAVE = "clave-cadena-lab-32-bytes-xxxxxx".getBytes(StandardCharsets.UTF_8);

    @Test
    void encadena_eventos_y_la_cadena_verifica() {
        var pub = new PublicadorAuditoriaEnMemoria();
        var svc = new ProcesoAuditoria(pub, CLAVE);

        EventoAuditoria e1 = svc.registrar("empresa-a", "ana", "SELECT", "t_demo");
        EventoAuditoria e2 = svc.registrar("empresa-a", "ana", "SELECT", "t_demo");
        EventoAuditoria e3 = svc.registrar("empresa-a", "ana", "UPDATE", "t_demo");

        assertEquals(ProcesoAuditoria.GENESIS, e1.hashPrevio());  // génesis
        assertEquals(e1.hash(), e2.hashPrevio());                  // enlace
        assertEquals(e2.hash(), e3.hashPrevio());
        assertEquals("ana", e3.usuarioFinal());                    // atribución
        assertTrue(ProcesoAuditoria.verificarCadena(CLAVE, pub.eventos()));
    }

    @Test
    void manipular_un_evento_rompe_la_cadena() {
        var pub = new PublicadorAuditoriaEnMemoria();
        var svc = new ProcesoAuditoria(pub, CLAVE);
        svc.registrar("empresa-a", "ana", "SELECT", "t_demo");
        EventoAuditoria e2 = svc.registrar("empresa-a", "ana", "SELECT", "t_demo");
        svc.registrar("empresa-a", "ana", "UPDATE", "t_demo");

        // Alteramos la acción de e2 conservando su hash (ataque): la verificación debe fallar.
        List<EventoAuditoria> manipulada = new ArrayList<>(pub.eventos());
        manipulada.set(1, new EventoAuditoria(e2.idEvento(), e2.empresa(), e2.usuarioFinal(),
                "DELETE", e2.recurso(), e2.en(), e2.hashPrevio(), e2.hash()));

        assertFalse(ProcesoAuditoria.verificarCadena(CLAVE, manipulada), "manipulación detectada");
    }

    @Test
    void reordenar_rompe_el_enlace() {
        var pub = new PublicadorAuditoriaEnMemoria();
        var svc = new ProcesoAuditoria(pub, CLAVE);
        svc.registrar("empresa-a", "ana", "SELECT", "t_demo");
        svc.registrar("empresa-a", "ana", "UPDATE", "t_demo");

        List<EventoAuditoria> reordenada = new ArrayList<>(pub.eventos());
        java.util.Collections.reverse(reordenada);

        assertFalse(ProcesoAuditoria.verificarCadena(CLAVE, reordenada), "enlace roto por reorden");
    }

    @Test
    void clave_distinta_no_verifica() {
        var pub = new PublicadorAuditoriaEnMemoria();
        var svc = new ProcesoAuditoria(pub, CLAVE);
        svc.registrar("empresa-a", "ana", "SELECT", "t_demo");

        byte[] otra = "clave-distinta-de-32-bytes-xxxxx".getBytes(StandardCharsets.UTF_8);
        assertFalse(ProcesoAuditoria.verificarCadena(otra, pub.eventos()));
    }
}
