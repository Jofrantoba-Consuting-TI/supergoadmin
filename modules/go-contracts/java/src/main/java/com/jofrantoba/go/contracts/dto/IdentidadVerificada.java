package com.jofrantoba.go.contracts.dto;

import java.time.Instant;
import java.util.Set;

/** Lo que afirma del usuario un token del IdP <b>ya verificado</b>. */
public record IdentidadVerificada(String usuario, String empresa, Set<String> roles,
                                  Instant emitidaEn, Instant expiraEn) {

    public IdentidadVerificada {
        roles = Set.copyOf(roles);
    }
}
