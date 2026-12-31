package com.jofrantoba.go.sdk;

/** Falla de la fachada del SDK (p.ej. al devolver la conexión al cerrar la sesión). */
public final class ClienteGoException extends RuntimeException {
    public ClienteGoException(String msg, Throwable causa) {
        super(msg, causa);
    }
}
