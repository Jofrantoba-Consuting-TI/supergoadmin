package com.jofrantoba.go.adaptador.runtime;

/**
 * No se pudo provisionar o revocar una credencial <i>runtime-owned</i> (P0-04). Compartida por los proveedores y
 * revocadores de todos los motores (PostgreSQL, MySQL, SQL Server, Oracle): el host la atrapa igual sea cual sea el motor.
 */
public final class CredencialRuntimeException extends RuntimeException {

    public CredencialRuntimeException(String mensaje, Throwable causa) {
        super(mensaje, causa);
    }

    public CredencialRuntimeException(String mensaje) {
        super(mensaje);
    }
}
