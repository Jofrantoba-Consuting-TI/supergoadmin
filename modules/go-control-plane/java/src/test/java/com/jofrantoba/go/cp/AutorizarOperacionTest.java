package com.jofrantoba.go.cp;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.cp.adaptador.PublicadorAuditoriaEnMemoria;
import com.jofrantoba.go.cp.adaptador.RepositorioPoliticaEnMemoria;
import com.jofrantoba.go.cp.proceso.AccesoDenegadoException;
import com.jofrantoba.go.cp.proceso.AutorizarOperacion;
import com.jofrantoba.go.cp.proceso.ProcesoAuditoria;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** T3 · AutorizarOperación — decisor en Process, 2.º rol con permisos distintos, negación auditada. */
class AutorizarOperacionTest {

    private static final byte[] K_AUDIT = "clave-cadena-lab-32-bytes-xxxxxx".getBytes(StandardCharsets.UTF_8);

    private static Concesion concesion(String rol, String usuario) {
        Instant ahora = Instant.now();
        return new Concesion("c-1", "empresa-a", rol, usuario, ahora, ahora.plusSeconds(900));
    }

    private RepositorioPoliticaEnMemoria politicasDeDosRoles() {
        return new RepositorioPoliticaEnMemoria()
                .define("empresa-a", "lectura", "SELECT")
                .define("empresa-a", "escritura", "SELECT", "INSERT", "UPDATE", "DELETE");
    }

    @Test
    void segundo_rol_tiene_permisos_distintos() {
        var autz = new AutorizarOperacion(politicasDeDosRoles());

        assertTrue(autz.permite(concesion("lectura", "ana"), "SELECT"));
        assertFalse(autz.permite(concesion("lectura", "ana"), "UPDATE"), "lectura no escribe");

        assertTrue(autz.permite(concesion("escritura", "bruno"), "UPDATE"), "escritura sí");
        assertTrue(autz.permite(concesion("escritura", "bruno"), "SELECT"));
    }

    @Test
    void rol_sin_politica_deniega_por_defecto() {
        var autz = new AutorizarOperacion(politicasDeDosRoles());
        assertFalse(autz.permite(concesion("fantasma", "ana"), "SELECT"), "default-deny");
    }

    @Test
    void negacion_queda_auditada() {
        var pub = new PublicadorAuditoriaEnMemoria();
        var autz = new AutorizarOperacion(politicasDeDosRoles(), new ProcesoAuditoria(pub, K_AUDIT));

        autz.permite(concesion("lectura", "ana"), "DELETE");

        assertEquals(1, pub.eventos().size());
        assertEquals("ACCESO_DENEGADO:DELETE", pub.eventos().get(0).accion());
        assertEquals("ana", pub.eventos().get(0).usuarioFinal());
    }

    @Test
    void permitido_no_audita_negacion() {
        var pub = new PublicadorAuditoriaEnMemoria();
        var autz = new AutorizarOperacion(politicasDeDosRoles(), new ProcesoAuditoria(pub, K_AUDIT));
        autz.permite(concesion("lectura", "ana"), "SELECT");
        assertTrue(pub.eventos().isEmpty(), "una operación permitida no genera negación");
    }

    @Test
    void exigir_lanza_si_denegado() {
        var autz = new AutorizarOperacion(politicasDeDosRoles());
        assertThrows(AccesoDenegadoException.class,
                () -> autz.exigir(concesion("lectura", "ana"), "DELETE"));
    }
}
