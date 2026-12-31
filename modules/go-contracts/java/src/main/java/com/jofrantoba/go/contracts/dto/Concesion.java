package com.jofrantoba.go.contracts.dto;

import java.time.Instant;

/**
 * Concesion de acceso resuelta por el plano de control.
 * NO contiene secretos: solo a quien, a que empresa/fuente/rol y hasta cuando.
 */
public record Concesion(
        String idConcesion,
        String empresa,
        String rol,
        String usuarioFinal,
        Instant emitidaEn,
        Instant expiraEn,
        String fuente) {

    public Concesion {
        fuente = Fuentes.validar(fuente);
    }

    /** En la fuente principal. */
    public Concesion(String idConcesion, String empresa, String rol, String usuarioFinal, Instant emitidaEn,
                     Instant expiraEn) {
        this(idConcesion, empresa, rol, usuarioFinal, emitidaEn, expiraEn, Fuentes.PRINCIPAL);
    }

    /** Ver {@link Fuentes#rolCalificado}. */
    public String rolCalificado() {
        return Fuentes.rolCalificado(fuente, rol);
    }
}
