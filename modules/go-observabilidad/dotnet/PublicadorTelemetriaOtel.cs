using System.Collections.Generic;
using Microsoft.Extensions.Logging;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;

namespace Jofrantoba.Go.Observabilidad
{
    /// <summary>
    /// Adaptador Control-Out de <see cref="IPublicadorTelemetria"/> sobre OpenTelemetry (ADR-019):
    /// emite un LogRecord estructurado con la convencion <c>go.*</c>. Usa solo <c>ILogger</c> (OTel
    /// se enchufa como proveedor de logging en la composicion raiz, OTLP sobre TLS 1.3 -> Collector);
    /// el <c>trace_id</c> lo adjunta OTel desde <c>Activity.Current</c>.
    ///
    /// No-fuga de secretos (D2): solo lee los campos seguros de <see cref="EventoTelemetria"/>.
    /// Paridad con PublicadorTelemetriaOtel de Java.
    /// </summary>
    public sealed class PublicadorTelemetriaOtel : IPublicadorTelemetria
    {
        private readonly ILogger _logger;

        public PublicadorTelemetriaOtel(ILogger logger)
        {
            _logger = logger;
        }

        public void Publicar(EventoTelemetria e)
        {
            var estado = new List<KeyValuePair<string, object?>>
            {
                new("go.empresa", e.Empresa),
                new("go.operacion", AtributoTelemetria.Nombre(e.Operacion)),
                new("go.resultado", AtributoTelemetria.Nombre(e.Resultado)),
                new("go.latencia_ms", e.LatenciaMillis)
            };
            if (e.Rol != null)
            {
                estado.Add(new("go.rol", e.Rol));
            }
            if (e.Motor != null)
            {
                estado.Add(new("go.motor", e.Motor));
            }

            var nivel = e.Resultado switch
            {
                Resultado.Ok => LogLevel.Information,
                Resultado.Denegado => LogLevel.Warning,
                Resultado.FailClosed => LogLevel.Error,
                _ => LogLevel.Information
            };

            _logger.Log(nivel, default, estado, null,
                (_, _) => "go." + AtributoTelemetria.Nombre(e.Operacion) + " " + AtributoTelemetria.Nombre(e.Resultado));
        }
    }
}
