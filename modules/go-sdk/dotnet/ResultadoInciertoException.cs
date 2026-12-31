using System;

namespace Jofrantoba.Go.Sdk
{
    /// <summary>
    /// Se pidio confirmar la transaccion y no se sabe si la BD lo hizo: por ejemplo, la conexion se corto antes de la
    /// respuesta. <b>No se reintenta</b>, porque podria aplicarse dos veces. Quien llama debe comprobarlo, por ejemplo
    /// buscando la clave de idempotencia que guardo en la misma transaccion. Paridad con Java.
    /// </summary>
    public sealed class ResultadoInciertoException : Exception
    {
        public ResultadoInciertoException(Exception causa)
            : base("no se sabe si la transaccion se confirmo: compruebelo antes de repetirla", causa) { }
    }
}
