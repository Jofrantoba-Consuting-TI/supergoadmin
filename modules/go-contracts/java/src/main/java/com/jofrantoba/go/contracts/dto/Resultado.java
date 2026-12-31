package com.jofrantoba.go.contracts.dto;

/** Desenlace de una operación (atributo {@code go.resultado}). ADR-019 · D3. */
public enum Resultado {
    OK,
    FAIL_CLOSED,
    DENEGADO;

    public String atributo() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
