using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Data.Common;
using System.Diagnostics;
using System.Linq;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using Jofrantoba.Go.Adapters.Cupo;
using Jofrantoba.Go.Adapters.Definicion;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Adapters.Rotacion;
using Jofrantoba.Go.Adapters.Transporte;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using MySqlConnector;
using Npgsql;
using Testcontainers.MySql;
using Xunit;
using Xunit.Abstractions;

namespace Jofrantoba.Go.Adapters.E2E
{
    public sealed class DosMotoresFixture : IAsyncLifetime
    {
        public CentralFixture Central { get; } = new();
        public MySqlContainer MySql { get; } = new MySqlBuilder().WithImage("mysql:8.0")
            .WithDatabase("rrhh").WithUsername("root").WithPassword("root").Build();

        public async Task InitializeAsync()
        {
            await Task.WhenAll(Central.InitializeAsync(), MySql.StartAsync());
            Central.Sql("CREATE DATABASE ventas");
            Central.Sql("CREATE DATABASE ventas2");
        }

        public async Task DisposeAsync()
        {
            await MySql.DisposeAsync();
            await Central.DisposeAsync();
        }
    }

    /// <summary>
    /// Una aplicacion con dos bases de motores distintos de la misma empresa: ventas (PostgreSQL) y rrhh
    /// (MySQL). Paridad con MultiplesBasesTest.
    /// </summary>
    public sealed class MultiplesBasesE2E : IClassFixture<DosMotoresFixture>, IDisposable
    {
        private const string E = "empresa-a";
        private const string QVentas = "SELECT current_database() || '/' || current_setting('go.usuario_final')";
        private const string QRrhh = "SELECT CONCAT(DATABASE(), '/', @go_usuario_final)";
        private static readonly byte[] K = Encoding.UTF8.GetBytes("sello-lab-32-bytes-aes256-xxxxxx");

        private readonly DosMotoresFixture _f;
        private readonly ITestOutputHelper _salida;
        private readonly RegistroGeneracionValkey _generaciones;
        private readonly FuenteDatosMultiTenantPool _fuente;

        private sealed class PorReferencia : IProveedorCredencial, IRevocadorCredencial
        {
            public CredencialEfimera Obtener(Descriptor d) => d.SecretoRef == "pg"
                ? new("postgres", "postgres".ToCharArray(), "", DateTimeOffset.UtcNow.AddHours(1))
                : new("root", "root".ToCharArray(), "", DateTimeOffset.UtcNow.AddHours(1));

            public void Revocar(string leaseId) { }
        }

        public MultiplesBasesE2E(DosMotoresFixture f, ITestOutputHelper salida)
        {
            _f = f;
            _salida = salida;
            CentralFixture c = f.Central;
            c.Valkey.Execute("FLUSHALL");
            c.Sql("DELETE FROM go_definicion_pool; DELETE FROM go_fuente; DELETE FROM go_empresa;"
                + "INSERT INTO go_empresa VALUES ('empresa-a');"
                + $"INSERT INTO go_fuente VALUES ('empresa-a', 'ventas', 'POSTGRESQL', '127.0.0.1', {c.Puerto}, 'ventas', 3),"
                + $"('empresa-a', 'rrhh', 'MYSQL', '127.0.0.1', {f.MySql.GetMappedPublicPort(3306)}, 'rrhh', 2);"
                + "INSERT INTO go_definicion_pool VALUES ('d-v', 'empresa-a', 'ventas', 'lectura', 'SET_ROLE', 'pg', 10),"
                + "('d-r', 'empresa-a', 'rrhh', 'lectura', 'SET_ROLE', 'my', 5)");
            var definiciones = new RepositorioDefinicionPoolValkey(new RepositorioDefinicionPoolAdo(c.Central), c.Valkey, K, "go:");
            _generaciones = new RegistroGeneracionValkey(c.Valkey, "go:");
            var secretos = new PorReferencia();
            _fuente = new FuenteDatosMultiTenantPool(definiciones, secretos, new PropagadorIdentidadMultimotor(), 99,
                BordeBd.Abridor((motor, cadena) => motor == "MYSQL" ? new MySqlConnection(cadena) : new NpgsqlConnection(cadena),
                    _ => new TransporteBd(ModoTransporte.Plano, null)),
                OpcionesRotacion.PorDefecto(_generaciones, secretos, "replica-1"),
                new OpcionesCupo(new ControlCuposValkey(c.Valkey, new LimitesDefinidos(definiciones).De, "go:"), TimeSpan.FromMilliseconds(500)));
        }

        public void Dispose() => _fuente.Dispose();

        private DbConnection Abrir(string baseLogica, string usuario = "ana") => _fuente.GetConnection(new Concesion(
            "c", E, "lectura", usuario, DateTimeOffset.UtcNow, DateTimeOffset.UtcNow.AddMinutes(1), baseLogica));

        private static string Leer(DbConnection cx, string q)
        {
            using DbCommand cmd = cx.CreateCommand();
            cmd.CommandText = q; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo de la prueba
            object v = cmd.ExecuteScalar()!;
            return v is byte[] b ? Encoding.UTF8.GetString(b) : v.ToString()!;
        }

        private static void Esperar(Func<bool> listo)
        {
            var reloj = Stopwatch.StartNew();
            while (!listo())
            {
                Assert.True(reloj.Elapsed < TimeSpan.FromSeconds(20), "el cambio no se aplico en 20 s");
                Thread.Sleep(200);
            }
        }

        private void Docker(string orden)
        {
            using Process p = Process.Start("docker", orden + " " + _f.MySql.Id);
            p.WaitForExit();
            Assert.Equal(0, p.ExitCode);
        }

        private int HastaElLimite(string baseLogica)
        {
            var abiertas = new List<DbConnection>();
            try
            {
                while (true)
                {
                    abiertas.Add(Abrir(baseLogica));
                }
            }
            catch (CupoAgotadoException e)
            {
                Assert.EndsWith("empresa-a, fuente " + baseLogica, e.Message);
                return abiertas.Count;
            }
            finally
            {
                abiertas.ForEach(c => c.Dispose());
            }
        }

        [Fact]
        public void Usa_las_dos_a_la_vez_cada_una_con_su_motor_y_la_identidad_del_usuario()
        {
            using (DbConnection v = Abrir("ventas"))
            using (DbConnection r = Abrir("rrhh", "luis"))
            {
                Assert.Equal("ventas/ana", Leer(v, QVentas));
                Assert.Equal("rrhh/luis", Leer(r, QRrhh));
            }
            Assert.Equal(10, _fuente.MaximoActual(E, "ventas", "lectura"));
            Assert.Equal(5, _fuente.MaximoActual(E, "rrhh", "lectura"));
            Assert.Throws<KeyNotFoundException>(() => Abrir("principal")); // no se definio
            Assert.Throws<KeyNotFoundException>(() => Abrir("compras"));
        }

        [Fact]
        public void Con_carga_cruzada_ninguna_peticion_recibe_la_base_o_el_usuario_de_otra()
        {
            var fallos = new ConcurrentQueue<string>();
            Thread[] hilos = Enumerable.Range(0, 8).Select(h => new Thread(() =>
            {
                (string b, string q) = h % 2 == 0 ? ("ventas", QVentas) : ("rrhh", QRrhh);
                for (int i = 0; i < 200; i++)
                {
                    try
                    {
                        using DbConnection c = Abrir(b, "u" + h);
                        string visto = Leer(c, q);
                        if (visto != b + "/u" + h)
                        {
                            fallos.Enqueue(visto);
                        }
                    }
                    catch (Exception e)
                    {
                        fallos.Enqueue(e.ToString());
                    }
                }
            })).ToArray();
            foreach (Thread t in hilos) { t.Start(); }
            foreach (Thread t in hilos) { t.Join(); }
            Assert.Empty(fallos);
        }

        [Fact]
        public void Agotar_el_limite_de_una_no_quita_conexiones_a_la_otra()
        {
            using (Abrir("rrhh"))
            using (Abrir("rrhh"))
            {
                Assert.Throws<CupoAgotadoException>(() => Abrir("rrhh"));
                Assert.Equal(3, HastaElLimite("ventas"));
            }
            Assert.Equal(2, HastaElLimite("rrhh"));
        }

        [Fact]
        public void Rotar_una_no_toca_el_pool_de_la_otra()
        {
            string ventas, rrhh;
            using (DbConnection v = Abrir("ventas"))
            using (DbConnection r = Abrir("rrhh"))
            {
                ventas = Leer(v, "SELECT pg_backend_pid()");
                rrhh = Leer(r, "SELECT CONNECTION_ID()");
            }
            _generaciones.Avanzar(E, "rrhh:lectura");
            Esperar(() =>
            {
                using DbConnection r = Abrir("rrhh");
                return Leer(r, "SELECT CONNECTION_ID()") != rrhh;
            });
            using (DbConnection v = Abrir("ventas"))
            {
                Assert.Equal(ventas, Leer(v, "SELECT pg_backend_pid()"));
            }
            Esperar(() => _generaciones.Anteriores(E, "rrhh:lectura", long.MaxValue).Count == 1); // solo la nueva
            Assert.NotEqual(0, _generaciones.Actual(E, "rrhh:lectura"));
            Assert.Equal(0, _generaciones.Actual(E, "ventas:lectura"));
        }

        [Fact]
        public void Desactivar_una_la_cierra_y_la_otra_sigue()
        {
            Abrir("ventas").Dispose();
            Abrir("rrhh").Dispose();
            _f.Central.Sql("UPDATE go_fuente SET activa = false WHERE fuente = 'rrhh'");
            Esperar(() =>
            {
                try
                {
                    Abrir("rrhh").Dispose();
                    return false;
                }
                catch (KeyNotFoundException)
                {
                    return true;
                }
            });
            Esperar(() => _generaciones.Anteriores(E, "rrhh:lectura", long.MaxValue).Count == 0);
            using DbConnection v = Abrir("ventas");
            Assert.Equal("ventas", Leer(v, "SELECT current_database()"));
        }

        [Fact]
        public void Si_una_base_deja_de_responder_la_otra_ni_se_frena_ni_deja_de_recibir_cambios()
        {
            Abrir("ventas").Dispose();
            Abrir("rrhh").Dispose();
            bool seguir = true;
            long peorMs = 0;
            int atendidas = 0;
            var fallos = new ConcurrentQueue<string>();
            var hilos = new List<Thread>();
            Docker("pause");
            try
            {
                for (int i = 0; i < 4; i++) // la aplicacion insiste con la que no responde
                {
                    var t = new Thread(() =>
                    {
                        while (Volatile.Read(ref seguir))
                        {
                            try { Abrir("rrhh").Dispose(); } catch { /* es lo esperado mientras no responda */ }
                        }
                    }) { IsBackground = true };
                    hilos.Add(t);
                    t.Start();
                }
                _generaciones.Avanzar(E, "rrhh:lectura"); // y ademas hay que cambiarle el pool
                var sana = new Thread(() =>
                {
                    while (Volatile.Read(ref seguir))
                    {
                        var reloj = Stopwatch.StartNew();
                        try
                        {
                            using DbConnection v = Abrir("ventas");
                            Leer(v, "SELECT 1");
                            atendidas++;
                        }
                        catch (Exception e)
                        {
                            fallos.Enqueue(e.ToString());
                        }
                        peorMs = Math.Max(peorMs, reloj.ElapsedMilliseconds);
                    }
                });
                sana.Start();
                Thread.Sleep(3000);
                _f.Central.Sql("UPDATE go_fuente SET base_datos = 'ventas2' WHERE fuente = 'ventas'");
                var cambio = Stopwatch.StartNew();
                Esperar(() =>
                {
                    using DbConnection v = Abrir("ventas");
                    return Leer(v, "SELECT current_database()") == "ventas2";
                });
                long aplicadoMs = cambio.ElapsedMilliseconds;
                Volatile.Write(ref seguir, false);
                sana.Join();
                _salida.WriteLine($"con rrhh sin responder: ventas {atendidas} atendidas, peor {peorMs} ms, cambio en {aplicadoMs} ms");
                Assert.Empty(fallos);
                Assert.True(atendidas > 100, "atendidas: " + atendidas);
                Assert.True(peorMs < 2000, "peor espera en ventas: " + peorMs + " ms");
                Assert.True(aplicadoMs < 13_000, "el cambio de ventas tardo " + aplicadoMs + " ms");
            }
            finally
            {
                Volatile.Write(ref seguir, false);
                Docker("unpause");
            }
            hilos.ForEach(t => t.Join(TimeSpan.FromSeconds(40)));
            Esperar(() => // al volver, se recupera sola
            {
                try
                {
                    using DbConnection r = Abrir("rrhh");
                    return Leer(r, "SELECT DATABASE()") == "rrhh";
                }
                catch (Exception)
                {
                    return false;
                }
            });
        }
    }
}
