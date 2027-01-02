using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Diagnostics;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using Jofrantoba.Go.Adapters.Cupo;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Adapters.Rotacion;
using Jofrantoba.Go.Adapters.Transporte;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Npgsql;
using StackExchange.Redis;
using Testcontainers.PostgreSql;
using Testcontainers.Redis;
using Xunit;
using Xunit.Abstractions;

namespace Jofrantoba.Go.Adapters.E2E
{
    public sealed class BaseConciliador : IAsyncLifetime
    {
        private readonly RedisContainer _vk = new RedisBuilder().WithImage("valkey/valkey:8.1-alpine").Build();
        private readonly PostgreSqlContainer _pg = new PostgreSqlBuilder().WithImage("postgres:16-alpine").Build();
        private ConnectionMultiplexer _mux = null!;

        public IDatabase Valkey => _mux.GetDatabase();
        public int Puerto => _pg.GetMappedPublicPort(5432);

        public async Task InitializeAsync()
        {
            await Task.WhenAll(_vk.StartAsync(), _pg.StartAsync());
            _mux = await ConnectionMultiplexer.ConnectAsync(_vk.GetConnectionString());
            foreach (string u in new[] { "app", "u1", "u2" }) { Sql("create role " + u + " login password 'app'"); }
        }

        public async Task DisposeAsync()
        {
            _mux.Dispose();
            await Task.WhenAll(_vk.DisposeAsync().AsTask(), _pg.DisposeAsync().AsTask());
        }

        public NpgsqlConnection Admin()
        {
            var cx = new NpgsqlConnection(_pg.GetConnectionString() + ";Pooling=false");
            cx.Open();
            return cx;
        }

        public object? Sql(string q)
        {
            using NpgsqlConnection cx = Admin();
            using var k = new NpgsqlCommand(q, cx);
            return k.ExecuteScalar();
        }
    }

    /// <summary>
    /// El lugar de una replica que deja de responder sigue ocupado hasta comprobar en PostgreSQL que su sesion se
    /// cerro, y el limite por servidor suma a todas las empresas. Paridad con ConciliadorCuposTest de Java.
    /// </summary>
    public sealed class ConciliadorE2E : IClassFixture<BaseConciliador>
    {
        private static readonly TimeSpan Corta = TimeSpan.FromSeconds(1);
        private readonly BaseConciliador _b;
        private readonly ITestOutputHelper _salida;

        public ConciliadorE2E(BaseConciliador b, ITestOutputHelper salida)
        {
            _b = b;
            _salida = salida;
            b.Valkey.Execute("FLUSHALL");
            Control(1).DeclararLibroNuevo();
        }

        private long Abiertas(string usuario) => (long)_b.Sql($"select count(*) from pg_stat_activity where usename = '{usuario}'")!;

        private static Descriptor Descriptor(string empresa, string rol, int puerto) =>
            new("d", empresa, rol, "POSTGRESQL", "127.0.0.1", puerto, "postgres", "SET_ROLE", "x");

        private ControlCuposValkey Control(long limite) => new ControlCuposValkey(_b.Valkey, limite, "go:", Corta).ReteniendoInciertos();

        private sealed class Repo : IRepositorioDescriptor
        {
            private readonly int _puerto;
            public Repo(int puerto) { _puerto = puerto; }
            public Descriptor? Buscar(string e, string r) => Descriptor(e, r, _puerto);
        }

        private sealed class Proveedor : IProveedorCredencial
        {
            public CredencialEfimera Obtener(Descriptor d) => new("app", "app".ToCharArray(), "", DateTimeOffset.UtcNow.AddHours(1));
        }

        private ConciliadorCupos Conciliador() =>
            new(Control(1), new Repo(_b.Puerto), new TerminadorSesionesAdoNet(_ => _b.Admin()));

        private FuenteDatosMultiTenantPool Replica(OpcionesCupo cupo) => new(new Repo(_b.Puerto), new Proveedor(),
            new PropagadorIdentidadPostgres(), 10, BordeBd.Abridor((_, cs) => new NpgsqlConnection(cs), ModoTransporte.Plano, null), null, cupo);

        private static System.Data.Common.DbConnection Abrir(FuenteDatosMultiTenantPool f, string empresa) =>
            f.GetConnection(new Concesion("c", empresa, "lectura", "ana", DateTimeOffset.UtcNow, DateTimeOffset.UtcNow.AddMinutes(15)));

        private static void Esperar(Func<bool> que) => Assert.True(SpinWait.SpinUntil(() => { Thread.Sleep(50); return que(); }, 10_000));

        /// <summary>Una replica que se queda sin Valkey: su permiso deja de renovarse, pero su conexion sigue abierta.</summary>
        private NpgsqlConnection Aislada(ControlCuposValkey c, string empresa, string permiso, string usuario)
        {
            Assert.True(c.Adquirir(empresa, "aislada", permiso));
            c.Abriendo(empresa, "aislada", permiso, SesionBd.De(usuario, Descriptor(empresa, "lectura", _b.Puerto)));
            var cx = new NpgsqlConnection($"Host=127.0.0.1;Port={_b.Puerto};Database=postgres;Username={usuario};Password=app;Pooling=false");
            cx.Open();
            c.Abierta(empresa, "aislada", permiso);
            return cx;
        }

        [Fact]
        public void El_lugar_sigue_ocupado_hasta_que_la_sesion_se_cierra()
        {
            ControlCuposValkey c = Control(1);
            using (Aislada(c, "e", "p", "u1"))
            {
                Assert.Equal($"o\u001fu1\u001fe\u001fprincipal\u001flectura\u001fPOSTGRESQL://127.0.0.1:{_b.Puerto}/postgres\u001faislada",
                    (string?)_b.Valkey.HashGet("go:e:cupo:sesiones", "p")); // mismo formato que Java
                Thread.Sleep(2300); // mas que la vigencia y que lo que antes duraba la clave
                Assert.False(c.Adquirir("e", "otra", "q"));
                Assert.Equal(new ConciliadorCupos.Resultado(0, 1), Conciliador().Conciliar());
                Assert.False(c.Adquirir("e", "otra", "q"));
                Assert.Equal(1, Abiertas("u1")); // conciliar no corta a nadie
            }
            Esperar(() => Abiertas("u1") == 0);
            Assert.Equal(new ConciliadorCupos.Resultado(1, 0), Conciliador().Conciliar());
            Assert.True(c.Adquirir("e", "otra", "q"));
            Assert.Equal(new ConciliadorCupos.Resultado(0, 0), Conciliador().Conciliar());
        }

        [Fact]
        public void Si_la_replica_reaparece_recupera_su_lugar()
        {
            ControlCuposValkey c = Control(1);
            using (Aislada(c, "e", "p", "u1"))
            {
                Thread.Sleep(1200);
                Assert.False(c.Adquirir("e", "otra", "q"));
                c.Renovar("e", "aislada", new[] { "p" });
                Assert.Equal(1, c.EnUso("e")); // no se cuenta dos veces
                Assert.Equal(new ConciliadorCupos.Resultado(0, 0), Conciliador().Conciliar());
            }
            c.Liberar("e", "aislada", "p");
            Thread.Sleep(300);
            Assert.Equal(0, c.EnUso("e"));
            Assert.False(_b.Valkey.KeyExists("go:e:cupo:sesiones"));
        }

        [Fact]
        public void Con_un_usuario_compartido_libera_solo_las_que_sobran()
        {
            ControlCuposValkey c = Control(3);
            using FuenteDatosMultiTenantPool viva = Replica(new OpcionesCupo(c, TimeSpan.FromMilliseconds(500)));
            using var a = Abrir(viva, "e");
            NpgsqlConnection cerrada = Aislada(c, "e", "p1", "app");
            using (Aislada(c, "e", "p2", "app"))
            {
                cerrada.Dispose();
                Thread.Sleep(1500);
                Esperar(() => Abiertas("app") == 2);
                Assert.Equal(new ConciliadorCupos.Resultado(1, 1), Conciliador().Conciliar());
                Assert.Equal(2, c.EnUso("e")); // tantos lugares como sesiones
            }
            Esperar(() => Abiertas("app") == 1);
            Assert.Equal(new ConciliadorCupos.Resultado(1, 0), Conciliador().Conciliar());
        }

        [Fact]
        public void Lo_que_no_se_puede_comprobar_sigue_contando()
        {
            ControlCuposValkey c = Control(2);
            Aislada(c, "e", "p", "u1").Dispose();
            Thread.Sleep(1200);
            bool conecto = false;
            var otraBase = new ConciliadorCupos(c, new Repo(1), new TerminadorSesionesAdoNet(_ => { conecto = true; return _b.Admin(); }));
            Assert.Equal(new ConciliadorCupos.Resultado(0, 1), otraBase.Conciliar());
            Assert.False(conecto); // no se conecta a lo que diga Valkey
            Assert.Equal(1, otraBase.LiberarSinComprobar("e", Fuentes.Principal, "ops", "la base se dio de baja"));
            Assert.Equal(0, c.EnUso("e"));
        }

        [Fact]
        public void Si_se_detuvo_al_abrir_espera_otra_pasada()
        {
            ControlCuposValkey c = Control(1);
            Assert.True(c.Adquirir("e", "x", "p"));
            c.Abriendo("e", "x", "p", SesionBd.De("u1", Descriptor("e", "lectura", _b.Puerto)));
            Thread.Sleep(1200);
            ConciliadorCupos conciliador = Conciliador();
            Assert.Equal(new ConciliadorCupos.Resultado(0, 1), conciliador.Conciliar());
            Assert.Equal(new ConciliadorCupos.Resultado(1, 0), conciliador.Conciliar());
        }

        /// <summary>Anota una sesion ya abierta sin abrirla en PostgreSQL: para el conciliador, esta cerrada.</summary>
        private void AnotadaAbierta(ControlCuposValkey c, string participante, string permiso, string usuario)
        {
            Assert.True(c.Adquirir("e", participante, permiso));
            c.Abriendo("e", participante, permiso, SesionBd.De(usuario, Descriptor("e", "lectura", _b.Puerto)));
            Assert.True(c.Abierta("e", participante, permiso));
        }

        // P0-02: al comprobar que ya no estan las sesiones de un participante que dejo de renovar, el conciliador lo
        // releva en el mismo paso en que devuelve sus lugares. Si reaparece, no vuelve a ocuparlos. Paridad con Java.
        [Fact]
        public void P0_02_releva_al_participante_que_dejo_de_renovar_y_no_resucita_sus_permisos()
        {
            ControlCuposValkey zombi = Control(2);
            Aislada(zombi, "e", "p", "u1").Dispose(); // su sesion ya no esta en PostgreSQL
            Thread.Sleep(1200); // deja de renovar: su permiso vence y queda incierto
            Esperar(() => Abiertas("u1") == 0);
            Assert.Equal(new ConciliadorCupos.Resultado(1, 0), Conciliador().Conciliar());

            zombi.Renovar("e", "aislada", new[] { "p" });
            Assert.Equal(0, zombi.EnUso("e")); // su permiso viejo no resucita al renovar
            zombi.Dudoso("e", "aislada", "p");
            Assert.Equal(0, zombi.EnUso("e")); // ni al declararlo dudoso
            Assert.False(zombi.Adquirir("e", "aislada", "p2")); // no toma lugares
            Assert.Throws<InvalidOperationException>(() => zombi.Abriendo("e", "aislada", "p2",
                SesionBd.De("u1", Descriptor("e", "lectura", _b.Puerto)))); // no abre
            Assert.True(zombi.Adquirir("e", "otra", "q1")); // los demas participantes siguen tomando
            Assert.True(zombi.Adquirir("e", "otra", "q2")); // el zombi no ocupa ninguno de los dos lugares
        }

        // P0-02: nunca se releva a un participante vivo, ni al que renueva ni al que quedo ocioso tras una conexion dudosa.
        [Fact]
        public void P0_02_no_releva_a_los_participantes_vivos_del_mismo_ambito()
        {
            ControlCuposValkey c = Control(3);
            Assert.True(c.Adquirir("e", "viva", "v"));
            AnotadaAbierta(c, "viva", "v2", "u1");
            c.Dudoso("e", "viva", "v2"); // su cierre fallo: el lugar queda incierto
            AnotadaAbierta(c, "ociosa", "o", "u2");
            c.Dudoso("e", "ociosa", "o"); // su unica conexion; no le quedan permisos que renovar
            for (int i = 0; i < 6; i++)
            {
                Thread.Sleep(250);
                c.Renovar("e", "viva", new[] { "v" });
            }
            Assert.Equal(new ConciliadorCupos.Resultado(2, 0), Conciliador().Conciliar());
            Assert.True(c.Adquirir("e", "viva", "v3")); // la que renueva no fue relevada
            Assert.True(c.Adquirir("e", "ociosa", "o2")); // la ociosa tampoco: nunca dejo de renovar un permiso
        }

        // P0-02: una instancia nueva del participante relevado (generacion posterior) sigue operando.
        [Fact]
        public void P0_02_una_instancia_nueva_del_participante_relevado_sigue_operando()
        {
            ControlCuposValkey zombi = Control(2);
            AnotadaAbierta(zombi, "aislada", "p", "u1");
            Thread.Sleep(1200);
            Assert.Equal(new ConciliadorCupos.Resultado(1, 0), Conciliador().Conciliar());
            Assert.False(zombi.Adquirir("e", "aislada", "p2")); // la instancia vieja quedo relevada

            ControlCuposValkey nueva = Control(2);
            Assert.True(nueva.Adquirir("e", "aislada", "n"));
            nueva.Abriendo("e", "aislada", "n", SesionBd.De("u1", Descriptor("e", "lectura", _b.Puerto)));
            Assert.True(nueva.Abierta("e", "aislada", "n"));
            nueva.Renovar("e", "aislada", new[] { "n" });
            Assert.Equal(1, nueva.EnUso("e"));
            Assert.Equal(new ConciliadorCupos.Resultado(0, 0), Conciliador().Conciliar());
        }

        // P0-02: una anotacion de una version anterior, sin participante, se concilia igual y no releva a nadie.
        [Fact]
        public void P0_02_una_anotacion_sin_participante_se_concilia_sin_relevar()
        {
            _b.Valkey.HashSet("go:e:cupo:sesiones", "viejo",
                $"o\u001fu1\u001fe\u001fprincipal\u001flectura\u001fPOSTGRESQL://127.0.0.1:{_b.Puerto}/postgres");
            _b.Valkey.SortedSetAdd("go:e:cupo", "r:viejo", double.PositiveInfinity);
            _b.Valkey.SetAdd("go:cupos", "e");
            ControlCuposValkey c = Control(1);
            Assert.Equal("", c.Anotadas("e")[0].Participante);
            Assert.Equal(new ConciliadorCupos.Resultado(1, 0), Conciliador().Conciliar());
            Assert.Equal(0, c.EnUso("e"));
        }

        [Fact]
        public void Una_sesion_de_un_usuario_borrado_se_cuenta()
        {
            _b.Sql("create role temporal login password 'app'");
            var t = new TerminadorSesionesAdoNet(_ => _b.Admin());
            Descriptor d = Descriptor("e", "lectura", _b.Puerto);
            using var cx = new NpgsqlConnection($"Host=127.0.0.1;Port={_b.Puerto};Database=postgres;Username=temporal;Password=app;Pooling=false");
            cx.Open();
            _b.Sql("drop role temporal");
            Assert.Equal(0, t.Contar(d, "temporal")); // PostgreSQL ya no sabe de quien es
            Assert.Equal(1, t.ContarPosibles(d, "temporal"));
            Assert.Equal(0, t.ContarPosibles(d, "u2")); // a un usuario que existe no se le suma
        }

        [Fact]
        public void El_limite_por_servidor_suma_a_todas_las_empresas()
        {
            var atendidas = new ConcurrentDictionary<string, int>();
            var replicas = new List<FuenteDatosMultiTenantPool>();
            var hilos = new List<Thread>();
            bool fin = false;
            Exception? fallo = null;
            long maximo = 0;
            try
            {
                foreach (string empresa in new[] { "a", "b", "c" })
                {
                    // Cada base admite 4 y son tres: sin el limite del servidor llegarian a 12.
                    FuenteDatosMultiTenantPool f = Replica(new OpcionesCupo(Control(4), TimeSpan.FromSeconds(10)).ConLimitePorServidor(Control(5)));
                    replicas.Add(f);
                    for (int i = 0; i < 4; i++)
                    {
                        var t = new Thread(() =>
                        {
                            while (!Volatile.Read(ref fin))
                            {
                                try
                                {
                                    using var cx = Abrir(f, empresa);
                                    using var k = cx.CreateCommand();
                                    k.CommandText = "select pg_sleep(0.01)";
                                    k.ExecuteNonQuery();
                                    atendidas.AddOrUpdate(empresa, 1, (_, n) => n + 1);
                                }
                                catch (Exception e) { Interlocked.CompareExchange(ref fallo, e, null); }
                            }
                        });
                        t.Start();
                        hilos.Add(t);
                    }
                }
                using NpgsqlConnection admin = _b.Admin();
                using var contar = new NpgsqlCommand("select count(*) from pg_stat_activity where usename = 'app'", admin);
                var reloj = Stopwatch.StartNew();
                while (reloj.Elapsed < TimeSpan.FromSeconds(5))
                {
                    maximo = Math.Max(maximo, (long)contar.ExecuteScalar()!);
                    Thread.Sleep(5);
                }
            }
            finally
            {
                Volatile.Write(ref fin, true);
                hilos.ForEach(t => t.Join());
                replicas.ForEach(r => r.Dispose());
            }
            _salida.WriteLine($"servidor con limite 5 y tres empresas: maximo {maximo}, atendidas {string.Join(", ", atendidas)}");
            Assert.Null(fallo);
            Assert.InRange(maximo, 4, 5);
            Assert.Equal(3, atendidas.Count(x => x.Value > 20));
            Thread.Sleep(300);
            Assert.Equal(0, Control(5).EnUso(Fuentes.AmbitoServidor("POSTGRESQL", "127.0.0.1", _b.Puerto)));
            Assert.All(new[] { "a", "b", "c" }, e => Assert.Equal(0, Control(5).EnUso(e)));
        }

        [Fact]
        public void Lleno_el_servidor_lo_dice_y_no_gasta_lugares_de_la_base()
        {
            string servidor = Fuentes.AmbitoServidor("POSTGRESQL", "127.0.0.1", _b.Puerto);
            Assert.True(new ControlCuposValkey(_b.Valkey, 1, "go:").Adquirir(servidor, "otro", "z"));
            ControlCuposValkey deBase = Control(4);
            using FuenteDatosMultiTenantPool f = Replica(new OpcionesCupo(deBase, TimeSpan.FromMilliseconds(500)).ConLimitePorServidor(Control(1)));
            var e = Assert.Throws<CupoAgotadoException>(() => Abrir(f, "e"));
            Assert.Contains($"servidor 127.0.0.1:{_b.Puerto}", e.Message);
            Assert.Equal(0, deBase.EnUso("e"));
        }
    }
}
