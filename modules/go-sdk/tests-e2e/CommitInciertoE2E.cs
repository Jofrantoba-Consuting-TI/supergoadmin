using System;
using System.Data.Common;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Jofrantoba.Go.ControlPlane.Proceso;
using Npgsql;
using Testcontainers.PostgreSql;
using Xunit;
using Xunit.Abstractions;

namespace Jofrantoba.Go.Sdk.E2E
{
    /// <summary>Auditoria P0-05: PostgreSQL confirma, la respuesta se pierde y el pago no se repite. Paridad con Java.</summary>
    public sealed class CommitInciertoE2E : IAsyncLifetime
    {
        private static readonly byte[] K = Encoding.UTF8.GetBytes("clave-lab-32-bytes-xxxxxxxxxxxxx");
        private readonly PostgreSqlContainer _pg = new PostgreSqlBuilder().WithImage("postgres:16-alpine").Build();
        private readonly ITestOutputHelper _salida;

        public CommitInciertoE2E(ITestOutputHelper salida) { _salida = salida; }
        public Task InitializeAsync() => _pg.StartAsync();
        public Task DisposeAsync() => _pg.DisposeAsync().AsTask();

        /// <summary>Entre la aplicacion y PostgreSQL: deja pasar el primer COMMIT, se queda con la respuesta y corta.</summary>
        private sealed class CortaTrasCommit : IDisposable
        {
            private readonly TcpListener _entrada = new(IPAddress.Loopback, 0);
            private readonly int _destino;
            public int Cortes;

            public CortaTrasCommit(int destino)
            {
                _destino = destino;
                _entrada.Start();
                _ = Task.Run(async () =>
                {
                    while (true)
                    {
                        TcpClient app = await _entrada.AcceptTcpClientAsync();
                        var bd = new TcpClient();
                        await bd.ConnectAsync(IPAddress.Loopback, _destino);
                        var callar = new StrongBox();
                        _ = Copiar(app, bd, callar, true);
                        _ = Copiar(bd, app, callar, false);
                    }
                });
            }

            public int Puerto => ((IPEndPoint)_entrada.LocalEndpoint).Port;

            private sealed class StrongBox { public volatile bool Valor; }

            private async Task Copiar(TcpClient de, TcpClient a, StrongBox callar, bool ida)
            {
                var b = new byte[8192];
                try
                {
                    int n;
                    while ((n = await de.GetStream().ReadAsync(b)) > 0)
                    {
                        if (ida && Encoding.Latin1.GetString(b, 0, n).Contains("COMMIT\0") && Interlocked.Exchange(ref Cortes, 1) == 0)
                        {
                            callar.Valor = true;
                        }
                        if (!ida && callar.Valor)
                        {
                            break; // la BD ya respondio: confirmo
                        }
                        await a.GetStream().WriteAsync(b.AsMemory(0, n));
                    }
                }
                catch (Exception e) when (e is IOException or ObjectDisposedException or InvalidOperationException) { /* cortado */ }
                de.Dispose();
                a.Dispose();
            }

            public void Dispose() => _entrada.Stop();
        }

        private sealed class Repo : IRepositorioDescriptor
        {
            private readonly int _puerto;
            public Repo(int puerto) { _puerto = puerto; }
            public Descriptor? Buscar(string e, string r) => new("d", e, r, "POSTGRESQL", "127.0.0.1", _puerto, "postgres", "SET_ROLE", "x");
        }

        private sealed class Proveedor : IProveedorCredencial
        {
            public CredencialEfimera Obtener(Descriptor d) => new("postgres", "postgres".ToCharArray(), "", DateTimeOffset.UtcNow.AddHours(1));
        }

        [Fact]
        public void Postgresql_confirma_y_se_pierde_la_respuesta()
        {
            using var admin = new NpgsqlConnection(_pg.GetConnectionString());
            admin.Open();
            using (var c = new NpgsqlCommand("create table pago (importe int)", admin)) { c.ExecuteNonQuery(); }
            using var red = new CortaTrasCommit(_pg.GetMappedPublicPort(5432));
            using var f = new FuenteDatosMultiTenantPool(new Repo(red.Puerto), new Proveedor(), new PropagadorIdentidadPostgres(), 2,
                (d, u, s) =>
                {
                    var cx = new NpgsqlConnection(
                        $"Host={d.Host};Port={d.Puerto};Database={d.BaseDatos};Username={u};Password={s};Pooling=false;SSL Mode=Disable");
                    cx.Open();
                    return cx;
                });
            ClienteGo go = ClienteGo.Crear().Concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K))).Fuente(f).Construir();
            int Pagar(SesionGo s, DbTransaction tx)
            {
                using DbCommand k = s.Conexion.CreateCommand();
                k.Transaction = tx;
                k.CommandText = "insert into pago values (100)";
                return k.ExecuteNonQuery();
            }
            // Insiste aunque el error no traiga SQLSTATE: lo que decide no es el error, sino haber pedido el commit.
            var insistente = new PoliticaReintento { EsTransitorio = _ => true };
            Exception? e = Record.Exception(() => go.EnTransaccion("empresa-a", "escritura", "ana", TimeSpan.FromMinutes(5), Pagar, insistente));
            Assert.Equal(1, red.Cortes);
            using var contar = new NpgsqlCommand("select count(*) from pago", admin);
            long pagos = (long)contar.ExecuteScalar()!;
            _salida.WriteLine($"pagos registrados: {pagos}, la aplicacion recibio: {e?.GetType().Name ?? "nada"}");
            Assert.Equal(1, pagos);
            Assert.IsType<ResultadoInciertoException>(e);
            go.EnTransaccion("empresa-a", "escritura", "ana", TimeSpan.FromMinutes(5), Pagar); // el pool sigue sirviendo
        }
    }
}
