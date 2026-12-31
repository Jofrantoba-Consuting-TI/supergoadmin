package com.jofrantoba.go.cp.proceso;

import com.jofrantoba.go.contracts.dto.EventoAuditoria;
import com.jofrantoba.go.contracts.puerto.SoloPruebas;
import com.jofrantoba.go.contracts.puerto.PublicadorAuditoria;
import com.jofrantoba.go.crypto.GoSym1;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

/**
 * Caso de uso <b>PublicarAuditoría</b> (Process, ADR-001). Encadena cada evento con
 * el anterior mediante <b>HMAC-SHA-256</b> ({@code go-crypto}): el hash de un evento
 * depende de sus campos y del hash del evento previo, de modo que alterar u ordenar
 * mal cualquier evento rompe la cadena de forma detectable (tamper-evident).
 *
 * <p>El tope de la cadena se mantiene en memoria para el esqueleto de INC-01; en
 * producción proviene del almacén append-only (nota en el adaptador).
 */
public final class ProcesoAuditoria {

    /** Hash raíz de la cadena (antes del primer evento). */
    public static final String GENESIS = "0".repeat(64);

    private static final String SEP = "\u001f";

    private final PublicadorAuditoria publicador;
    private final byte[] claveCadena;
    private String ultimoHash = GENESIS;

    /** Lo que falta para usarlo en producción; vacío = nada. */
    public List<String> problemasProduccion() {
        return publicador instanceof SoloPruebas ? List.of("la auditoría se guarda en memoria y se pierde al reiniciar") : List.of();
    }

    public ProcesoAuditoria(PublicadorAuditoria publicador, byte[] claveCadena) {
        this.publicador = publicador;
        this.claveCadena = claveCadena.clone();
    }

    /** Registra y publica un evento atribuido al usuario final, encadenado al previo. */
    public EventoAuditoria registrar(String empresa, String usuarioFinal, String accion, String recurso) {
        String id = UUID.randomUUID().toString();
        Instant en = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        String hashPrevio = ultimoHash;
        String hash = hash(claveCadena, id, empresa, usuarioFinal, accion, recurso, en, hashPrevio);

        EventoAuditoria evento = new EventoAuditoria(
                id, empresa, usuarioFinal, accion, recurso, en, hashPrevio, hash);
        publicador.publicar(evento);
        ultimoHash = hash;
        return evento;
    }

    /** Verifica enlaces y hashes de la cadena completa desde {@link #GENESIS}. */
    public static boolean verificarCadena(byte[] claveCadena, List<EventoAuditoria> eventos) {
        String previo = GENESIS;
        for (EventoAuditoria e : eventos) {
            if (!previo.equals(e.hashPrevio())) {
                return false; // enlace roto (evento faltante o reordenado)
            }
            String recomputado = hash(claveCadena,
                    e.idEvento(), e.empresa(), e.usuarioFinal(), e.accion(), e.recurso(), e.en(), e.hashPrevio());
            if (!recomputado.equals(e.hash())) {
                return false; // evento manipulado
            }
            previo = e.hash();
        }
        return true;
    }

    private static String hash(byte[] clave, String id, String empresa, String usuarioFinal,
                               String accion, String recurso, Instant en, String hashPrevio) {
        String canonico = String.join(SEP,
                id, empresa, usuarioFinal, accion, recurso,
                Long.toString(en.toEpochMilli()), hashPrevio);
        return GoSym1.toHex(GoSym1.blindIndex(clave, canonico.getBytes(StandardCharsets.UTF_8)));
    }
}
