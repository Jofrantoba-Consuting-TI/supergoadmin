using System;
using System.Diagnostics;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using Jofrantoba.Go.Adapters.Cupo;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Adapters.Rotacion;
using Jofrantoba.Go.Adapters.Tests;
using Jofrantoba.Go.Adapters.Transporte;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Npgsql;
using StackExchange.Redis;
using Testcontainers.PostgreSql;
using Testcontainers.Redis;
using Xunit;

namespace Jofrantoba.Go.Adapters.E2E
{
    /// <summary>
    /// CR-G3-9 - Cupo sobre Valkey y PostgreSQL reales. El criterio se mide en la BD
    /// (<c>pg_stat_activity</c>): conexiones <b>abiertas</b>. Paridad con ControlCuposValkeyTest y
    /// CupoPoolPostgresTest.
    /// </summary>
    public sealed class CupoE2E : IAsyncLifetime
    {
        private readonly RedisContainer _vk = new RedisBuilder().WithImage("valkey/valkey:8.1-alpine").Build();
        private readonly PostgreSqlContainer _pg = new PostgreSqlBuilder().WithImage("postgres:16-alpine").Build();
        private ConnectionMultiplexer _mux = null!;

        public async Task InitializeAsync()
        {
            await Task.WhenAll(_vk.StartAsync(), _pg.StartAsync());
            _mux = await ConnectionMultiplexer.ConnectAsync(_vk.GetConnectionString());
        }

        public async Task DisposeAsync()
        {
            _mux.Dispose();
            await Task.WhenAll(_vk.DisposeAsync().AsTask(), _pg.DisposeAsync().AsTask());
        }

        private ControlCuposValkey Control(long limite, double vigencia = 15) =>
            new(_mux.GetDatabase(), limite, "go:", TimeSpan.FromSeconds(vigencia));

        [Fact]
        public async Task Cumple_las_reglas_es_atomico_y_vence_lo_de_una_replica_caida()
        {
            ReglasCupo.RespetaElLimiteYLibera(Control(3), "limite", 250);
            ReglasCupo.ReparteEntreParticipantes(Control(4), "reparto");

            using var salida = new ManualResetEventSlim();
            Task<bool>[] intentos = Enumerable.Range(0, 20).Select(i => Task.Factory.StartNew(() =>
            {
                salida.Wait();
                return Control(5).Adquirir("atomico", "pool-" + i % 4, "p" + i);
            }, TaskCreationOptions.LongRunning)).ToArray();
            salida.Set();
            Assert.Equal(5, (await Task.WhenAll(intentos)).Count(x => x));

            var corto = Control(2, vigencia: 1);
            Assert.True(corto.Adquirir("caida", "viva", "v"));
            Assert.True(corto.Adquirir("caida", "muerta", "m"));
            for (int i = 0; i < 6; i++)
            {
                await Task.Delay(250);
                corto.Renovar("caida", "viva", new[] { "v" });
            }
            Assert.Equal(1, corto.EnUso("caida"));
            Assert.Equal("p:viva|v", (string?)_mux.GetDatabase().SortedSetRangeByRank("go:caida:cupo").Single()); // formato de Java
        }

        // P0-01/02 fencing: un participante relevado por la autoridad no reaparece ocupando lugares (paridad con Java).
        [Fact]
        public void Un_participante_relevado_no_toma_ni_resucita_permisos_pero_una_instancia_nueva_si()
        {
            var viejo = Control(5);
            Assert.True(viejo.Adquirir("relevo", "p1", "perm1"));

            viejo.Fencer("relevo", "p1"); // la autoridad lo da por muerto

            Assert.False(viejo.Adquirir("relevo", "p1", "perm2"), "un participante relevado no toma lugares");

            // aunque pierda su anotacion, su renovar no la repone (la replica zombi no reaparece)
            _mux.GetDatabase().KeyDelete("go:relevo:cupo");
            viejo.Renovar("relevo", "p1", new[] { "perm1" });
            Assert.Equal(0, viejo.EnUso("relevo"));

            var nuevo = Control(5); // instancia nueva del mismo participante: generacion posterior
            Assert.True(nuevo.Adquirir("relevo", "p1", "perm3"), "una instancia nueva, no relevada, si toma lugares");
        }

        private sealed class Repo : IRepositorioDescriptor
        {
            private readonly PostgreSqlContainer _p;
            public Repo(PostgreSqlContainer p) { _p = p; }
            public Descriptor? Buscar(string e, string r) =>
                new("d", e, r, "POSTGRESQL", _p.Hostname, _p.GetMappedPublicPort(5432), "postgres", "SET_ROLE", "x");
        }

        private sealed class Proveedor : IProveedorCredencial
        {
            public CredencialEfimera Obtener(Descriptor d) => new("app", "app".ToCharArray(), "l", DateTimeOffset.UtcNow.AddHours(1));
        }

        private sealed class Revocador : IRevocadorCredencial
        {
            public int Revocadas;
            public void Revocar(string leaseId) => Interlocked.Increment(ref Revocadas);
        }

        [Fact]
        public void Rotar_con_el_cupo_lleno_pasa_al_pool_nuevo()
        {
            using (var admin = new NpgsqlConnection(_pg.GetConnectionString()))
            {
                admin.Open();
                using var c = new NpgsqlCommand("create role app login password 'app'", admin);
                c.ExecuteNonQuery();
            }
            var registro = new RegistroGeneracionValkey(_mux.GetDatabase(), "go:");
            var revocador = new Revocador();
            using var f = new FuenteDatosMultiTenantPool(new Repo(_pg), new Proveedor(), new PropagadorIdentidadPostgres(), 10,
                BordeBd.Abridor((_, cs) => new NpgsqlConnection(cs), ModoTransporte.Plano, null),
                OpcionesRotacion.PorDefecto(registro, revocador, "r1"), OpcionesCupo.PorDefecto(Control(1)));
            Concesion C()
            {
                var n = DateTimeOffset.UtcNow;
                return new Concesion("c", "rota", "lectura", "ana", n, n.AddMinutes(15));
            }
            f.GetConnection(C()).Dispose();
            long vigente = registro.Avanzar("rota", "lectura");
            bool Rotada() => Volatile.Read(ref revocador.Revocadas) > 0 && !registro.Anteriores("rota", "lectura", vigente).Any();
            var reloj = Stopwatch.StartNew();
            while (!Rotada() && reloj.Elapsed < TimeSpan.FromSeconds(8))
            {
                f.GetConnection(C()).Dispose();
                Assert.InRange(Control(1).EnUso("rota"), 0, 1);
                Thread.Sleep(20);
            }
            Assert.True(Rotada()); // no queda ninguna credencial anterior
            f.GetConnection(C()).Dispose();
            Assert.Equal(1, Control(1).EnUso("rota"));
        }

        [Fact]
        public void Al_escalar_replicas_nunca_se_superan_las_abiertas_y_todas_atienden()
        {
            using var admin = new NpgsqlConnection(_pg.GetConnectionString());
            admin.Open();
            using (var c = new NpgsqlCommand("create role app login password 'app'", admin)) { c.ExecuteNonQuery(); }
            EscalarConCupo.Verificar(_mux, "POSTGRESQL", _pg.GetMappedPublicPort(5432), "postgres", "app", "app",
                new PropagadorIdentidadPostgres(), cs => new NpgsqlConnection(cs), "select pg_sleep(0.01)", admin,
                "select count(*) from pg_stat_activity where usename = 'app'");
        }
    }
}
