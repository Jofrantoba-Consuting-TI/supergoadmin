package com.jofrantoba.go.cp;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.cp.adaptador.RegistroConcesionCifradoEnMemoria;
import com.jofrantoba.go.cp.proceso.ResultadoEmision;
import com.jofrantoba.go.cp.proceso.ProcesoConcesion;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** S1 · EmitirConcesion — pruebas del caso de uso sobre adaptador cifrado en memoria. */
class ProcesoConcesionTest {

    // Llaves de LABORATORIO de 32 bytes (AES-256 / HMAC). No son secretos.
    private static final byte[] K_INDEX = "indice-lab-32-bytes-xxxxxxxxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final byte[] K_SEAL = "sello-lab-32-bytes-aes256-xxxxxx".getBytes(StandardCharsets.UTF_8);

    private static ProcesoConcesion servicio(RegistroConcesionCifradoEnMemoria reg) {
        return new ProcesoConcesion(reg);
    }

    @Test
    void emite_y_resuelve_concesion() {
        var reg = new RegistroConcesionCifradoEnMemoria(K_INDEX, K_SEAL);
        var svc = servicio(reg);

        ResultadoEmision r = svc.emitir("empresa-a", "lectura", "ana@empresa-a", Duration.ofMinutes(15));
        assertNotNull(r.tokenOpaco());
        assertTrue(r.tokenOpaco().length() >= 43, "token >= 256 bits en base64url");

        Optional<Concesion> c = svc.resolver(r.tokenOpaco());
        assertTrue(c.isPresent());
        assertEquals("ana@empresa-a", c.get().usuarioFinal());
        assertEquals("empresa-a", c.get().empresa());
        assertEquals("lectura", c.get().rol());
    }

    @Test
    void token_no_es_la_llave_y_nada_se_guarda_en_claro() {
        var reg = new RegistroConcesionCifradoEnMemoria(K_INDEX, K_SEAL);
        var svc = servicio(reg);

        ResultadoEmision r = svc.emitir("empresa-a", "lectura", "ana@empresa-a", Duration.ofMinutes(15));
        // Ni el usuario final ni el token aparecen en claro dentro del blob cifrado.
        assertFalse(reg.algunBlobContieneTexto("ana@empresa-a"), "usuario final no debe estar en claro");
        assertFalse(reg.algunBlobContieneTexto(r.tokenOpaco()), "el token no debe estar en claro");
    }

    @Test
    void token_desconocido_no_resuelve() {
        var reg = new RegistroConcesionCifradoEnMemoria(K_INDEX, K_SEAL);
        var svc = servicio(reg);
        svc.emitir("empresa-a", "lectura", "ana", Duration.ofMinutes(15));
        assertTrue(svc.resolver("token-inventado").isEmpty());
    }

    @Test
    void revocacion_corta_el_acceso() {
        var reg = new RegistroConcesionCifradoEnMemoria(K_INDEX, K_SEAL);
        var svc = servicio(reg);

        ResultadoEmision r = svc.emitir("empresa-a", "lectura", "ana", Duration.ofMinutes(15));
        assertTrue(svc.resolver(r.tokenOpaco()).isPresent());
        svc.revocar(r.tokenOpaco());
        assertTrue(svc.resolver(r.tokenOpaco()).isEmpty());
    }

    @Test
    void concesion_expirada_falla_cerrado() throws InterruptedException {
        var reg = new RegistroConcesionCifradoEnMemoria(K_INDEX, K_SEAL);
        var svc = servicio(reg);

        ResultadoEmision r = svc.emitir("empresa-a", "lectura", "ana", Duration.ofMillis(300));
        assertTrue(svc.resolver(r.tokenOpaco()).isPresent());
        Thread.sleep(500);
        assertTrue(svc.resolver(r.tokenOpaco()).isEmpty(), "fail-closed al expirar el TTL");
    }
}
