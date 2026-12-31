using System;
using System.Collections.Generic;
using System.Data.Common;
using System.Diagnostics;
using System.IO;
using System.Runtime.CompilerServices;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using DotNet.Testcontainers.Builders;
using DotNet.Testcontainers.Containers;
using Jofrantoba.Go.Adapters.Cupo;
using Jofrantoba.Go.Adapters.Definicion;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Adapters.Transporte;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Npgsql;
using StackExchange.Redis;
using Testcontainers.PostgreSql;
using Xunit;

namespace Jofrantoba.Go.Adapters.E2E
{
    /// <summary>PostgreSQL central con las tablas de definiciones y Valkey, compartidos por la clase.</summary>
    public sealed class CentralFixture : IAsyncLifetime
    {
        private readonly PostgreSqlContainer _pg = new PostgreSqlBuilder().WithImage("postgres:16-alpine")
            .WithDatabase("postgres").WithUsername("postgres").WithPassword("postgres").Build();
        private readonly IContainer _valkey = new ContainerBuilder().WithImage("valkey/valkey:8.1-alpine")
            .WithPortBinding(6379, true)
            .WithWaitStrategy(Wait.ForUnixContainer().UntilMessageIsLogged("Ready to accept connections")).Build();

        public IDatabase Valkey { get; private set; } = null!;
        public int Puerto => _pg.GetMappedPublicPort(5432);

        public async Task InitializeAsync()
        {
            await Task.WhenAll(_pg.StartAsync(), _valkey.StartAsync());
            Valkey = (await ConnectionMultiplexer.ConnectAsync($"127.0.0.1:{_valkey.GetMappedPublicPort(6379)}")).GetDatabase();
            Sql(File.ReadAllText(Path.Combine(Aqui(), "../sql/definiciones-pool.sql")));
            foreach (string bd in new[] { "bd_a", "bd_a2", "bd_b" })
            {
                Sql("CREATE DATABASE " + bd);
            }
        }

        private static string Aqui([CallerFilePath] string ruta = "") => Path.GetDirectoryName(ruta)!;

        public async Task DisposeAsync()
        {
            Valkey.Multiplexer.Dispose();
            await _valkey.DisposeAsync();
            await _pg.DisposeAsync();
        }

        public DbConnection Central()
        {
            var cx = new NpgsqlConnection($"Host=127.0.0.1;Port={Puerto};Database=postgres;Username=postgres;Password=postgres;Pooling=false");
            cx.Open();
            return cx;
        }

        public void Sql(string s)
        {
            using DbConnection cx = Central();
            using DbCommand cmd = cx.CreateCommand();
            cmd.CommandText = s; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo de la prueba
            cmd.ExecuteNonQuery();
        }
    }

    /// <summary>Pools y limites definidos en el PostgreSQL central. Paridad con DefinicionCentralTest.</summary>
    public sealed class DefinicionE2E : IClassFixture<CentralFixture>, IDisposable
    {
        private static readonly byte[] K = Encoding.UTF8.GetBytes("sello-lab-32-bytes-aes256-xxxxxx");
        private readonly CentralFixture _c;
        private readonly FuenteDatosMultiTenantPool _fuente;

        private sealed class Fijo : IProveedorCredencial
        {
            public CredencialEfimera Obtener(Descriptor d) =>
                new("postgres", "postgres".ToCharArray(), "", DateTimeOffset.UtcNow.AddHours(1));
        }

        public DefinicionE2E(CentralFixture c)
        {
            _c = c;
            c.Valkey.Execute("FLUSHALL");
            c.Sql("DELETE FROM go_definicion_pool; DELETE FROM go_fuente; DELETE FROM go_empresa;"
                + "INSERT INTO go_empresa VALUES ('empresa-a'), ('empresa-b');"
                + $"INSERT INTO go_fuente VALUES ('empresa-a', 'principal', 'POSTGRESQL', '127.0.0.1', {c.Puerto}, 'bd_a', 3),"
                + $"('empresa-b', 'principal', 'POSTGRESQL', '127.0.0.1', {c.Puerto}, 'bd_b', 1);"
                + "INSERT INTO go_definicion_pool VALUES ('d-a', 'empresa-a', 'principal', 'lectura', 'SET_ROLE', 'r', 10),"
                + "('d-b', 'empresa-b', 'principal', 'lectura', 'SET_ROLE', 'r', 4)");
            var definiciones = new RepositorioDefinicionPoolValkey(new RepositorioDefinicionPoolAdo(c.Central), c.Valkey, K, "go:");
            _fuente = new FuenteDatosMultiTenantPool(definiciones, new Fijo(), new PropagadorIdentidadPostgres(), 99,
                BordeBd.Abridor((_, cadena) => new NpgsqlConnection(cadena), ModoTransporte.Plano, null), null,
                new OpcionesCupo(new ControlCuposValkey(c.Valkey, new LimitesDefinidos(definiciones).De, "go:"), TimeSpan.FromMilliseconds(500)));
        }

        public void Dispose() => _fuente.Dispose();

        private DbConnection Abrir(string empresa) => _fuente.GetConnection(
            new Concesion("c", empresa, "lectura", "ana", DateTimeOffset.UtcNow, DateTimeOffset.UtcNow.AddMinutes(1)));

        private static string Leer(DbConnection cx, string q)
        {
            using DbCommand cmd = cx.CreateCommand();
            cmd.CommandText = q; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo de la prueba
            return cmd.ExecuteScalar()!.ToString()!;
        }

        private int Sesiones(string bd)
        {
            using DbConnection cx = _c.Central();
            return int.Parse(Leer(cx, $"SELECT count(*) FROM pg_stat_activity WHERE datname = '{bd}'"));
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

        private int HastaElLimite(string empresa)
        {
            var abiertas = new List<DbConnection>();
            try
            {
                while (true)
                {
                    abiertas.Add(Abrir(empresa));
                }
            }
            catch (CupoAgotadoException)
            {
                return abiertas.Count;
            }
            finally
            {
                abiertas.ForEach(c => c.Dispose());
            }
        }

        [Fact]
        public void Cada_empresa_usa_su_base_su_tamano_y_su_limite()
        {
            using (DbConnection a = Abrir("empresa-a"))
            using (DbConnection b = Abrir("empresa-b"))
            {
                Assert.Equal("bd_a", Leer(a, "SELECT current_database()"));
                Assert.Equal("bd_b", Leer(b, "SELECT current_database()"));
            }
            Assert.Equal(10, _fuente.MaximoActual("empresa-a", "lectura"));
            Assert.Equal(4, _fuente.MaximoActual("empresa-b", "lectura"));
            Assert.Equal(3, HastaElLimite("empresa-a"));
            Assert.Equal(1, HastaElLimite("empresa-b"));
            Assert.Throws<KeyNotFoundException>(() => Abrir("empresa-z"));
        }

        [Fact]
        public void El_limite_del_servidor_se_define_en_el_centro()
        {
            _c.Sql("DELETE FROM go_servidor; INSERT INTO go_servidor VALUES ('POSTGRESQL', 'bd.interna', 5432, 7)");
            var limites = new LimitesDefinidos(new RepositorioDefinicionPoolValkey(
                new RepositorioDefinicionPoolAdo(_c.Central), _c.Valkey, K, "srv:"));
            Assert.Equal(7, limites.De(Fuentes.AmbitoServidor("POSTGRESQL", "BD.interna", 5432)));
            Assert.Throws<InvalidOperationException>(
                () => limites.De(Fuentes.AmbitoServidor("POSTGRESQL", "otro", 5432))); // sin definir, no se abre
        }

        [Fact]
        public void El_tamano_y_el_limite_se_cambian_en_caliente()
        {
            Assert.Equal(1, HastaElLimite("empresa-b"));
            _c.Sql("UPDATE go_definicion_pool SET tamano = 6 WHERE empresa = 'empresa-b';"
                + "UPDATE go_fuente SET limite_conexiones = 2 WHERE empresa = 'empresa-b'");
            Esperar(() => _fuente.MaximoActual("empresa-b", "lectura") == 6);
            Esperar(() => HastaElLimite("empresa-b") == 2);
        }

        [Fact]
        public void Si_cambia_la_base_se_pasa_a_un_pool_nuevo_sin_cortar_lo_que_esta_en_curso()
        {
            using (DbConnection enCurso = Abrir("empresa-a"))
            {
                _c.Sql("UPDATE go_fuente SET base_datos = 'bd_a2' WHERE empresa = 'empresa-a'");
                Esperar(() =>
                {
                    using DbConnection c = Abrir("empresa-a");
                    return Leer(c, "SELECT current_database()") == "bd_a2";
                });
                Assert.Equal("bd_a", Leer(enCurso, "SELECT current_database()"));
            }
            Esperar(() => Sesiones("bd_a") == 0);
        }

        [Fact]
        public void Al_desactivar_la_empresa_no_se_presta_mas_y_no_quedan_conexiones()
        {
            using (DbConnection enCurso = Abrir("empresa-a"))
            {
                _c.Sql("UPDATE go_empresa SET activa = false WHERE empresa = 'empresa-a'");
                Esperar(() =>
                {
                    try
                    {
                        Abrir("empresa-a").Dispose();
                        return false;
                    }
                    catch (KeyNotFoundException)
                    {
                        return true;
                    }
                });
                Assert.Equal("1", Leer(enCurso, "SELECT 1"));
            }
            Esperar(() => Sesiones("bd_a") == 0);
            Abrir("empresa-b").Dispose();
        }

        [Fact]
        public void Con_el_plano_de_control_caido_lo_abierto_sigue_sirviendo()
        {
            Abrir("empresa-a").Dispose();
            _c.Sql("ALTER TABLE go_definicion_pool RENAME TO fuera");
            try
            {
                Thread.Sleep(11_000); // vence la cache y se intenta releer
                using DbConnection c = Abrir("empresa-a");
                Assert.Equal("bd_a", Leer(c, "SELECT current_database()"));
            }
            finally
            {
                _c.Sql("ALTER TABLE fuera RENAME TO go_definicion_pool");
            }
        }
    }
}
