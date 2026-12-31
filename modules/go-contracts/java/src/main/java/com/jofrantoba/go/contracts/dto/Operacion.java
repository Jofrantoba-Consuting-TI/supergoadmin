package com.jofrantoba.go.contracts.dto;

/** Operación del flujo rector de GO (atributo {@code go.operacion}). ADR-019 · D3. */
public enum Operacion {
    RESOLVER_CONCESION,
    EMITIR_CREDENCIAL,
    ABRIR_POOL,
    PROPAGAR_IDENTIDAD,
    REVOCAR,
    CUPO;

    /** Valor en minúsculas para el atributo OTel (p.ej. {@code emitir_credencial}). */
    public String atributo() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
