package com.jofrantoba.go.contracts.dto;

import java.time.Instant;

/**
 * Evento de auditoria encadenado (hash-chain): {@code hash} cubre el contenido
 * del evento mas {@code hashPrevio}, para detectar manipulacion o borrado.
 */
public record EventoAuditoria(
        String idEvento,
        String empresa,
        String usuarioFinal,
        String accion,
        String recurso,
        Instant en,
        String hashPrevio,
        String hash) {
}
