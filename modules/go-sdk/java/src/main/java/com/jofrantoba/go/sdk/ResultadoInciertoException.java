package com.jofrantoba.go.sdk;

/**
 * Se pidió confirmar la transacción y no se sabe si la BD lo hizo: por ejemplo, la conexión se cortó antes de la
 * respuesta. <b>No se reintenta</b>, porque podría aplicarse dos veces. Quien llama debe comprobarlo, por ejemplo
 * buscando la clave de idempotencia que guardó en la misma transacción. Paridad con .NET.
 */
public final class ResultadoInciertoException extends RuntimeException {
    public ResultadoInciertoException(Throwable causa) {
        super("no se sabe si la transacción se confirmó: compruébelo antes de repetirla", causa);
    }
}
