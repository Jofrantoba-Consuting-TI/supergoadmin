using System;
using System.Collections.Generic;
using System.Diagnostics;
using Jofrantoba.Go.Contracts.Dto;

namespace Jofrantoba.Go.Contracts.Dto
{
    /// <summary>Operacion del flujo rector de GO (atributo <c>go.operacion</c>). ADR-019 D3.</summary>
    public enum Operacion
    {
        ResolverConcesion,
        EmitirCredencial,
        AbrirPool,
        PropagarIdentidad,
        Revocar,
        Cupo
    }

    /// <summary>Desenlace de una operacion (atributo <c>go.resultado</c>). ADR-019 D3.</summary>
    public enum Resultado
    {
        Ok,
        FailClosed,
        Denegado
    }

    /// <summary>Valores en snake_case para los atributos OTel (paridad con Java).</summary>
    public static class AtributoTelemetria
    {
        public static string Nombre(Operacion o) => o switch
        {
            Operacion.ResolverConcesion => "resolver_concesion",
            Operacion.EmitirCredencial => "emitir_credencial",
            Operacion.AbrirPool => "abrir_pool",
            Operacion.PropagarIdentidad => "propagar_identidad",
            Operacion.Revocar => "revocar",
            Operacion.Cupo => "cupo",
            _ => o.ToString().ToLowerInvariant()
        };

        public static string Nombre(Resultado r) => r switch
        {
            Resultado.Ok => "ok",
            Resultado.FailClosed => "fail_closed",
            Resultado.Denegado => "denegado",
            _ => r.ToString().ToLowerInvariant()
        };
    }

    /// <summary>
    /// Evento de telemetria operacional del flujo rector (ADR-019). Distinto de EventoAuditoria
    /// (tamper-evident, al SIEM). NO-FUGA DE SECRETOS POR CONSTRUCCION (D2): no hay campo para
    /// credenciales, token, llaves ni connection string. UsuarioFinal (PII) va en auditoria (D4).
    /// Paridad con EventoTelemetria de Java.
    /// </summary>
    public sealed record EventoTelemetria(
        string Empresa,
        string? Rol,
        Operacion Operacion,
        Resultado Resultado,
        string? Motor,
        long LatenciaMillis);

    /// <summary>
    /// Redactor (ADR-019 D2): al adjuntar contexto libre, solo pasan las claves de la allow-list
    /// <c>go.*</c>; cualquier otra (password, token, secret, URL con credenciales) se descarta.
    /// </summary>
    public static class RedactorTelemetria
    {
        public static readonly ISet<string> Permitidas = new HashSet<string>
        {
            "go.empresa", "go.rol", "go.operacion", "go.resultado", "go.motor",
            "go.grado", "go.latencia_ms"
        };

        public static bool Permitida(string clave) => Permitidas.Contains(clave);

        public static IDictionary<string, string> Sanear(IDictionary<string, string>? crudo)
        {
            var limpio = new Dictionary<string, string>();
            if (crudo != null)
            {
                foreach (var kv in crudo)
                {
                    if (kv.Value != null && Permitidas.Contains(kv.Key))
                    {
                        limpio[kv.Key] = kv.Value;
                    }
                }
            }
            return limpio;
        }
    }
}

namespace Jofrantoba.Go.Contracts.Puerto
{
    /// <summary>
    /// Puerto: publica un EventoTelemetria del flujo rector hacia OpenTelemetry (OTLP). Lo
    /// implementa un adaptador Control-Out; el nucleo no conoce OTel. Separado de IPublicadorAuditoria
    /// (ADR-019 D1).
    /// </summary>
    public interface IPublicadorTelemetria
    {
        void Publicar(EventoTelemetria evento);

        /// <summary>
        /// Publica una operacion ya terminada. Si falla, no se propaga: medir no puede cortar el acceso a la BD.
        /// </summary>
        /// <param name="inicio">El de <see cref="Stopwatch.GetTimestamp"/> al empezar.</param>
        void Anotar(string empresa, string? rol, Operacion operacion, Resultado resultado, string? motor, long inicio)
        {
            try
            {
                Publicar(new EventoTelemetria(empresa, rol, operacion, resultado, motor,
                    (long)Stopwatch.GetElapsedTime(inicio).TotalMilliseconds));
            }
            catch (Exception)
            {
                // se pierde el evento, no la operacion
            }
        }
    }

    /// <summary>La marca la excepcion de quien no obtuvo conexion por el limite de su base, no por una falla.</summary>
    public interface ICupoAgotado { }
}
