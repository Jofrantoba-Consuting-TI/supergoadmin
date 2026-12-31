package com.jofrantoba.go.contracts.dto;

import java.time.Instant;

/**
 * Credencial dinamica efimera emitida por el proveedor (Vault/OpenBao).
 * Vive SOLO dentro de Process el tiempo de abrir el pool; NO cruza el contrato de
 * frontera ni se registra. El {@code secreto} es {@code char[]} para poder borrarlo.
 */
public record CredencialEfimera(
        String usuario,
        char[] secreto,
        String leaseId,
        Instant expiraEn) {

    /** Borra el secreto de memoria cuando ya no se necesita. */
    public void limpiar() {
        if (secreto != null) {
            java.util.Arrays.fill(secreto, '\0');
        }
    }
}
