package com.jofrantoba.go.cp.proceso;

/** No existe descriptor de conexion para la (empresa, rol) dada. */
public class DescriptorNoEncontradoException extends RuntimeException {
    public DescriptorNoEncontradoException(String empresa, String rol) {
        super("sin descriptor para (empresa=" + empresa + ", rol=" + rol + ")");
    }
}
