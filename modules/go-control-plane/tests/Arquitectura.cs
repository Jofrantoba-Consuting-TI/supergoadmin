using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Linq;
using System.Reflection;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Jofrantoba.Go.ControlPlane.Proceso;
using Xunit;

namespace Jofrantoba.Go.ControlPlane.Tests
{
    /// <summary>
    /// Regla MPC-Limpio (ADR-001): <b>Process no depende de los adaptadores Control-Out</b>. En la
    /// superficie (ctors, metodos, propiedades, campos) de los tipos del namespace <c>...Proceso</c>
    /// no debe aparecer ningun tipo del namespace <c>...Adaptador</c>. Paridad con ArquitecturaMpcLimpioTest.
    /// </summary>
    public class ArquitecturaTests
    {
        private const string NsProceso = "Jofrantoba.Go.ControlPlane.Proceso";
        private const string NsAdaptador = "Jofrantoba.Go.ControlPlane.Adaptador";

        [Fact]
        public void Proceso_no_depende_de_los_adaptadores()
        {
            Assembly asm = typeof(ProcesoConcesion).Assembly;
            var procesoTipos = asm.GetTypes().Where(t => t.Namespace == NsProceso).ToList();
            Assert.NotEmpty(procesoTipos);

            var violaciones = new List<string>();
            foreach (Type t in procesoTipos)
            {
                foreach (Type referido in TiposEnSuperficie(t))
                {
                    if (referido.Namespace == NsAdaptador)
                        violaciones.Add($"{t.Name} -> {referido.Name}");
                }
            }

            Assert.True(violaciones.Count == 0,
                "Process no debe referir adaptadores (MPC-Limpio): " + string.Join(", ", violaciones));
        }

        private static IEnumerable<Type> TiposEnSuperficie(Type t)
        {
            const BindingFlags F = BindingFlags.Public | BindingFlags.NonPublic | BindingFlags.Instance | BindingFlags.Static | BindingFlags.DeclaredOnly;
            foreach (var c in t.GetConstructors(F))
                foreach (var p in c.GetParameters()) yield return p.ParameterType;
            foreach (var m in t.GetMethods(F))
            {
                yield return m.ReturnType;
                foreach (var p in m.GetParameters()) yield return p.ParameterType;
            }
            foreach (var f in t.GetFields(F)) yield return f.FieldType;
            foreach (var pr in t.GetProperties(F)) yield return pr.PropertyType;
        }
    }

    /// <summary>Smoke de rendimiento del nucleo: emitir+resolver muchas concesiones es rapido (en memoria).</summary>
    public class RendimientoNucleoTests
    {
        [Fact]
        public void Emitir_y_resolver_en_lote_es_rapido()
        {
            var reg = new RegistroConcesionCifradoEnMemoria(Lab.KIndex, Lab.KSeal);
            var svc = new ProcesoConcesion(reg);
            const int N = 2000;

            var sw = Stopwatch.StartNew();
            for (int i = 0; i < N; i++)
            {
                var r = svc.Emitir("empresa-a", "lectura", "u" + i + "@empresa-a", TimeSpan.FromMinutes(15));
                Assert.NotNull(svc.Resolver(r.TokenOpaco));
            }
            sw.Stop();

            // Umbral generoso (CI compartido): 2000 ciclos emitir+resolver cifrados < 5 s.
            Assert.True(sw.ElapsedMilliseconds < 5000,
                $"nucleo demasiado lento: {sw.ElapsedMilliseconds} ms para {N} ciclos");
        }
    }
}
