#nullable disable
using System;
using System.Collections.Generic;
using System.Data;
using System.Data.Common;
using System.Linq;
using System.Text;
using System.Threading;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Jofrantoba.Go.ControlPlane.Proceso;
using Xunit;

namespace Jofrantoba.Go.Sdk.Tests
{
    /// <summary>
    /// Regresiones de la auditoria tecnica v0.2: P0-03A (carrera de autorizacion) y P0-03B (corte fallido que se pierde).
    /// Paridad con AuditRegressionTest de Java.
    /// </summary>
    public class AuditRegressionTests
    {
        private static readonly byte[] K = Encoding.UTF8.GetBytes("clave-lab-de-32-bytes-xxxxxxxxxx");

        // ---------------------------------------------------------------------------------------------------------
        // P0-03A: una respuesta allow mas vieja no debe reponer un permiso que una denegacion mas nueva ya quito.
        // ---------------------------------------------------------------------------------------------------------
        private sealed class GobiernoLatch : IClienteGobierno
        {
            private readonly ManualResetEventSlim _solicitada = new(false);
            private readonly ManualResetEventSlim _devolver = new(false);
            private readonly Autorizacion _allow;
            private int _llamadas;

            public GobiernoLatch(Autorizacion allow) { _allow = allow; }

            public void EsperarSolicitada() => Assert.True(_solicitada.Wait(TimeSpan.FromSeconds(3)));
            public void Devolver() => _devolver.Set();

            public IReadOnlyList<Autorizacion> Autorizar(IReadOnlyList<AmbitoAcceso> l)
            {
                if (Interlocked.Increment(ref _llamadas) == 1)
                {
                    _solicitada.Set();
                    Assert.True(_devolver.Wait(TimeSpan.FromSeconds(3)), "timeout");
                    return l.Select(_ => _allow).ToArray(); // allow, pero llega DESPUES de la denegacion
                }
                return l.Select(_ => (Autorizacion)null).ToArray(); // denegacion concurrente (mas nueva)
            }
        }

        [Fact]
        public void Respuesta_antigua_no_debe_resucitar_autorizacion_denegada()
        {
            var alcance = new AmbitoAcceso("tenant", "servicio", "lectura", false);
            var allow = new Autorizacion("grant", "app/api", "prod", "bd", new HashSet<string> { "VER" }, 1,
                DateTimeOffset.UtcNow.AddSeconds(300), TimeSpan.FromSeconds(60));
            var g = new GobiernoLatch(allow);
            var a = new Autorizaciones(g);

            Exception fallo = null;
            var t = new Thread(() => { try { a.Exigir(alcance); } catch (Exception e) { fallo = e; } });
            t.Start();
            g.EsperarSolicitada();
            try
            {
                // Mientras la primera consulta sigue en vuelo, llega una denegacion: debe negar.
                Assert.Throws<AccesoDenegadoException>(() => a.Exigir(alcance));
            }
            finally
            {
                g.Devolver();
            }
            Assert.True(t.Join(TimeSpan.FromSeconds(3)));
            // Quien pregunto antes de la denegacion recibio su respuesta (no una excepcion)...
            Assert.Null(fallo);
            // ...pero el cache no debe quedar con el permiso repuesto por la respuesta tardia.
            Assert.Null(a.Vigente(alcance));
        }

        // ---------------------------------------------------------------------------------------------------------
        // P0-03B: si el corte fisico falla, la sesion no debe desaparecer de la vigilancia; se reintenta.
        // ---------------------------------------------------------------------------------------------------------
        private sealed class ConexionCortableFalla : DbConnection, IConexionCortable
        {
            private readonly Action _alCortar;
            public ConexionCortableFalla(Action alCortar) { _alCortar = alCortar; }
            public void Cortar() => _alCortar();

            public override string ConnectionString { get; set; }
            public override string Database => "appdb";
            public override string DataSource => "fake";
            public override string ServerVersion => "0";
            public override ConnectionState State => ConnectionState.Open;
            public override void ChangeDatabase(string databaseName) { }
            public override void Open() { }
            public override void Close() { }
            protected override DbTransaction BeginDbTransaction(IsolationLevel il) => throw new NotSupportedException();
            protected override DbCommand CreateDbCommand() => throw new NotSupportedException();
        }

        private sealed class FuenteCortable : IFuenteDatosMultiTenant
        {
            private readonly Func<DbConnection> _crear;
            public FuenteCortable(Func<DbConnection> crear) { _crear = crear; }
            public DbConnection GetConnection(Concesion concesion) => _crear();
        }

        [Fact]
        public void Si_el_corte_falla_debe_reintentarse_el_corte_de_la_sesion()
        {
            var lista = new ListaRevocacionEnMemoria();
            int intentos = 0;
            var primero = new ManualResetEventSlim(false);
            var fuente = new FuenteCortable(() => new ConexionCortableFalla(() =>
            {
                if (Interlocked.Increment(ref intentos) == 1)
                {
                    primero.Set();
                    throw new InvalidOperationException("fallo de red"); // el primer corte falla
                }
            }));

            using ClienteGo c = ClienteGo.Crear()
                .Concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K), lista))
                .Fuente(fuente)
                .VigilarSesiones(TimeSpan.FromMilliseconds(25))
                .Construir();
            using SesionGo s = c.AbrirSesion("e", "lectura", "ana", TimeSpan.FromSeconds(30));

            lista.RevocarUsuario("e", "ana", DateTimeOffset.UtcNow);
            Assert.True(primero.Wait(TimeSpan.FromSeconds(2)), "la vigilancia debe intentar cortar");
            Thread.Sleep(250);
            Assert.True(Volatile.Read(ref intentos) >= 2,
                $"el corte fallo; intentos={Volatile.Read(ref intentos)}; la sesion desaparecio de la vigilancia");
        }
    }
}
