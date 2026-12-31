using System.Collections.Generic;
using System.Diagnostics;
using System.Linq;
using Microsoft.Extensions.Logging;
using OpenTelemetry.Logs;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Observabilidad;
using Xunit;

namespace Jofrantoba.Go.Observabilidad.Tests
{
    /// <summary>
    /// Paridad con PublicadorTelemetriaOtelTest de Java (ADR-019): atributos go.*, severidad,
    /// correlacion por trace_id y —lo central— que ningun secreto llega a la senal.
    /// </summary>
    public class PublicadorTelemetriaOtelTests
    {
        private const string Secreto = "hunter2-NO-DEBE-APARECER";

        private static (PublicadorTelemetriaOtel pub, List<LogRecord> recs, ILoggerFactory fac) Nuevo()
        {
            var recs = new List<LogRecord>();
            var fac = LoggerFactory.Create(b =>
                b.AddOpenTelemetry(o =>
                {
                    o.IncludeFormattedMessage = true;
                    o.AddInMemoryExporter(recs);
                }));
            return (new PublicadorTelemetriaOtel(fac.CreateLogger("go-test")), recs, fac);
        }

        [Fact]
        public void Emite_atributos_go_y_severidad()
        {
            var (pub, recs, fac) = Nuevo();
            pub.Publicar(new EventoTelemetria("empresa-a", "lectura",
                Operacion.EmitirCredencial, Resultado.Ok, "POSTGRESQL", 12));
            fac.Dispose(); // flush

            var attrs = recs[0].Attributes!.ToDictionary(k => k.Key, v => v.Value);
            Assert.Equal("empresa-a", attrs["go.empresa"]);
            Assert.Equal("lectura", attrs["go.rol"]);
            Assert.Equal("emitir_credencial", attrs["go.operacion"]);
            Assert.Equal("ok", attrs["go.resultado"]);
            Assert.Equal("POSTGRESQL", attrs["go.motor"]);
            Assert.Equal(12L, attrs["go.latencia_ms"]);
            Assert.Equal(LogLevel.Information, recs[0].LogLevel);
        }

        [Fact]
        public void FailClosed_es_error()
        {
            var (pub, recs, fac) = Nuevo();
            pub.Publicar(new EventoTelemetria("empresa-a", "lectura",
                Operacion.ResolverConcesion, Resultado.FailClosed, null, 3));
            fac.Dispose();
            Assert.Equal(LogLevel.Error, recs[0].LogLevel);
        }

        [Fact]
        public void Correlaciona_con_el_trace_id_del_span_activo()
        {
            using var src = new ActivitySource("go-test");
            using var listener = new ActivityListener
            {
                ShouldListenTo = s => s.Name == "go-test",
                Sample = (ref ActivityCreationOptions<ActivityContext> _) => ActivitySamplingResult.AllDataAndRecorded
            };
            ActivitySource.AddActivityListener(listener);

            var (pub, recs, fac) = Nuevo();
            string traceId;
            using (var act = src.StartActivity("flujo-rector")!)
            {
                traceId = act.TraceId.ToString();
                pub.Publicar(new EventoTelemetria("empresa-a", "lectura",
                    Operacion.AbrirPool, Resultado.Ok, "MYSQL", 8));
            }
            fac.Dispose();

            Assert.Equal(traceId, recs[0].TraceId.ToString());
        }

        [Fact]
        public void Ningun_secreto_llega_a_la_senal()
        {
            var (pub, recs, fac) = Nuevo();
            pub.Publicar(new EventoTelemetria("empresa-a", "lectura",
                Operacion.PropagarIdentidad, Resultado.Ok, "SQLSERVER", 5));
            fac.Dispose();

            var r = recs[0];
            var volcado = (r.FormattedMessage ?? "");
            foreach (var kv in r.Attributes!)
            {
                volcado += "|" + kv.Key + "=" + kv.Value;
                Assert.True(RedactorTelemetria.Permitida(kv.Key), "clave fuera de la allow-list: " + kv.Key);
            }
            volcado = volcado.ToLowerInvariant();
            foreach (var prohibido in new[] { Secreto.ToLowerInvariant(), "password", "secret", "token", "jdbc:" })
            {
                Assert.DoesNotContain(prohibido, volcado);
            }
        }

        [Fact]
        public void Redactor_descarta_lo_no_permitido()
        {
            var crudo = new Dictionary<string, string>
            {
                ["go.empresa"] = "empresa-a",
                ["password"] = Secreto,
                ["token"] = "abc.def.ghi",
                ["go.credencial"] = "x"
            };
            var limpio = RedactorTelemetria.Sanear(crudo);
            Assert.Single(limpio);
            Assert.Equal("empresa-a", limpio["go.empresa"]);
        }
    }
}
