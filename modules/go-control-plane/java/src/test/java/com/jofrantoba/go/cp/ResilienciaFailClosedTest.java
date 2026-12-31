package com.jofrantoba.go.cp;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.puerto.ListaRevocacion;
import com.jofrantoba.go.contracts.puerto.RegistroConcesion;
import com.jofrantoba.go.cp.adaptador.RegistroConcesionCifradoEnMemoria;
import com.jofrantoba.go.cp.proceso.ProcesoConcesion;
import com.jofrantoba.go.cp.proceso.ResultadoEmision;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * G4 · Resiliencia <b>fail-closed</b>: cuando la infraestructura del plano de control
 * falla (registro Valkey u OpenBao/lista de revocación caídos), el broker <b>nunca
 * concede acceso</b> — propaga el fallo o devuelve vacío, jamás una concesión.
 *
 * <p>Invariante bajo prueba: <i>si no se puede comprobar que la concesión es válida y
 * no revocada, se deniega.</i> Un sistema fail-open haría lo contrario (conceder ante
 * la duda), que es justo el defecto que GO existe para evitar.
 */
class ResilienciaFailClosedTest {

    private static final byte[] K_INDEX = "indice-lab-32-bytes-xxxxxxxxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final byte[] K_SEAL = "sello-lab-32-bytes-aes256-xxxxxx".getBytes(StandardCharsets.UTF_8);

    /** True solo si se obtuvo una concesión vigente; cualquier fallo cuenta como denegación. */
    private static boolean concedeAcceso(ProcesoConcesion proceso, String token) {
        try {
            Optional<Concesion> c = proceso.resolver(token);
            return c.isPresent();
        } catch (RuntimeException falloInfra) {
            return false; // fail-closed: el fallo de infra NO concede
        }
    }

    @Test
    void control_positivo_infra_sana_si_concede() {
        var reg = new RegistroConcesionCifradoEnMemoria(K_INDEX, K_SEAL);
        var proceso = new ProcesoConcesion(reg);
        ResultadoEmision r = proceso.emitir("empresa-a", "lectura", "ana", Duration.ofMinutes(30));
        // Prueba que el banco SÍ puede observar una concesión → los negativos son significativos.
        assertTrue(concedeAcceso(proceso, r.tokenOpaco()), "con infra sana debe conceder");
    }

    @Test
    void registro_caido_no_concede() {
        RegistroConcesion registroCaido = new RegistroConcesion() {
            @Override public void guardar(Concesion c, String token, Duration ttl) {
                throw new RuntimeException("Valkey no disponible");
            }
            @Override public Optional<Concesion> resolver(String token) {
                throw new RuntimeException("Valkey no disponible");
            }
            @Override public void revocar(String token) {
                throw new RuntimeException("Valkey no disponible");
            }
        };
        var proceso = new ProcesoConcesion(registroCaido);
        assertFalse(concedeAcceso(proceso, "cualquier-token"),
                "registro caído → fail-closed (no concede)");
    }

    @Test
    void lista_de_revocacion_caida_no_concede() {
        // El registro está SANO y la concesión existe y está vigente...
        var reg = new RegistroConcesionCifradoEnMemoria(K_INDEX, K_SEAL);
        ListaRevocacion revocacionCaida = new ListaRevocacion() {
            @Override public void revocarEmpresa(String empresa, Instant cuando) { }
            @Override public void revocarUsuario(String empresa, String usuarioFinal, Instant cuando) { }
            @Override public Optional<Instant> revocadoEmpresa(String empresa) {
                throw new RuntimeException("OpenBao/lista de revocación no disponible");
            }
            @Override public Optional<Instant> revocadoUsuario(String empresa, String usuarioFinal) {
                throw new RuntimeException("OpenBao/lista de revocación no disponible");
            }
        };
        var proceso = new ProcesoConcesion(reg, revocacionCaida);
        ResultadoEmision r = proceso.emitir("empresa-a", "lectura", "ana", Duration.ofMinutes(30));

        // ...pero si NO se puede confirmar que no está revocada, se deniega.
        assertFalse(concedeAcceso(proceso, r.tokenOpaco()),
                "no se puede comprobar la revocación → fail-closed (no concede)");
    }
}
