package com.jofrantoba.go.cp.proceso;

/** La política no permite la operación, o el usuario no puede abrir la sesión (fail-closed). */
public class AccesoDenegadoException extends RuntimeException {
    public AccesoDenegadoException(String rol, String operacion) {
        super("el rol '" + rol + "' no permite la operación '" + operacion + "'");
    }

    public AccesoDenegadoException(String motivo) {
        super(motivo);
    }
}
