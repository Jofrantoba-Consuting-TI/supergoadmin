package com.jofrantoba.go.contracts.puerto;

import com.jofrantoba.go.contracts.dto.IdentidadVerificada;

/** Puerto: comprueba un token del IdP y extrae usuario, empresa y roles. */
public interface VerificadorIdentidad {

    /** @throws IdentidadRechazadaException si el token no es válido o le falta un dato */
    IdentidadVerificada verificar(String tokenIdp);

    /** El token no se acepta. El mensaje no incluye el token. */
    final class IdentidadRechazadaException extends RuntimeException {
        public IdentidadRechazadaException(String msg, Throwable causa) {
            super(msg, causa);
        }
    }
}
