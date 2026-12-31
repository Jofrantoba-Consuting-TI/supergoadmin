package com.jofrantoba.go.sdk;

/** Se agotaron los reintentos de una transacción transitoria (fail-closed). Paridad con .NET. */
public final class ReintentosAgotadosException extends RuntimeException {

    private final int intentos;

    public ReintentosAgotadosException(String mensaje, int intentos, Throwable causa) {
        super(mensaje, causa);
        this.intentos = intentos;
    }

    public int intentos() {
        return intentos;
    }
}
