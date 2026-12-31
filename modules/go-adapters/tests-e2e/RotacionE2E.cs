using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Data.Common;
using System.Diagnostics;
using System.Linq;
using System.Net.Http;
using System.Text;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using DotNet.Testcontainers.Builders;
using DotNet.Testcontainers.Containers;
using DotNet.Testcontainers.Networks;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Adapters.OpenBao;
using Jofrantoba.Go.Adapters.Rotacion;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Jofrantoba.Go.ControlPlane.Proceso;
using Npgsql;
using StackExchange.Redis;
using Testcontainers.PostgreSql;
using Testcontainers.Redis;
using Xunit;

namespace Jofrantoba.Go.Adapters.E2E
{
    /// <summary>PostgreSQL + OpenBao + Valkey reales, compartidos por las pruebas de rotacion.</summary>
    public sealed class LabRotacion : IAsyncLifetime
    {
        public const string Token = "root";
        public static readonly HttpClient Http = new() { Timeout = TimeSpan.FromSeconds(10) };
        private readonly INetwork _net = new NetworkBuilder().Build();
        private PostgreSqlContainer _pg = default!;
        private IContainer _bao = default!;
        private readonly RedisContainer _valkey = new RedisBuilder().WithImage("valkey/valkey:8.1-alpine").Build();
        private ConnectionMultiplexer _mux = default!;
        public string UrlBao = "";
        public IDatabase Db => _mux.GetDatabase();
        public RegistroGeneracionValkey Registro = default!;
        public string Host => _pg.Hostname;
        public int Puerto => _pg.GetMappedPublicPort(5432);

        public async Task InitializeAsync()
        {
            await _net.CreateAsync();
            _pg = new PostgreSqlBuilder().WithImage("postgres:16-alpine").WithNetwork(_net).WithNetworkAliases("pg-lab")
                .WithDatabase("appdb").WithUsername("postgres").WithPassword("postgres").Build();
            _bao = new ContainerBuilder().WithImage("openbao/openbao:2.2.0").WithNetwork(_net)
                .WithEnvironment("BAO_DEV_ROOT_TOKEN_ID", Token)
                .WithCommand("server", "-dev", "-dev-listen-address=0.0.0.0:8200").WithPortBinding(8200, true)
                .WithWaitStrategy(Wait.ForUnixContainer().UntilHttpRequestIsSucceeded(r => r.ForPath("/v1/sys/health").ForPort(8200)))
                .Build();
            await Task.WhenAll(_pg.StartAsync(), _bao.StartAsync(), _valkey.StartAsync());
            using (DbConnection c = Admin())
            {
                Uno(c, @"CREATE ROLE rol_app_lectura NOLOGIN; CREATE TABLE t_demo (id INT PRIMARY KEY, dato TEXT);
                         INSERT INTO t_demo VALUES (1, 'uno'); GRANT SELECT ON t_demo TO rol_app_lectura;");
            }
            _mux = await ConnectionMultiplexer.ConnectAsync(_valkey.GetConnectionString());
            Registro = new RegistroGeneracionValkey(Db, "go:");
            UrlBao = $"http://{_bao.Hostname}:{_bao.GetMappedPublicPort(8200)}";
            await Post("sys/mounts/database", new { type = "database" });
            await Post("database/config/pg-lab", new
            {
                plugin_name = "postgresql-database-plugin", allowed_roles = "*",
                connection_url = "postgresql://{{username}}:{{password}}@pg-lab:5432/appdb?sslmode=disable",
                username = "postgres", password = "postgres",
            });
            foreach ((string rol, string ttl) in new[] { ("largo", "15m"), ("corto", "6s") })
            {
                await Post("database/roles/" + rol, new
                {
                    db_name = "pg-lab", default_ttl = ttl, max_ttl = "1h",
                    creation_statements = "CREATE ROLE \"{{name}}\" WITH LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}'; GRANT rol_app_lectura TO \"{{name}}\";",
                    revocation_statements = "REVOKE rol_app_lectura FROM \"{{name}}\"; DROP ROLE IF EXISTS \"{{name}}\";",
                });
            }
        }

        public async Task DisposeAsync()
        {
            _mux?.Dispose();
            await _valkey.DisposeAsync();
            if (_bao != null) await _bao.DisposeAsync();
            if (_pg != null) await _pg.DisposeAsync();
            await _net.DeleteAsync();
        }

        private async Task Post(string ruta, object cuerpo)
        {
            using var req = new HttpRequestMessage(HttpMethod.Post, UrlBao + "/v1/" + ruta)
            { Content = new StringContent(JsonSerializer.Serialize(cuerpo), Encoding.UTF8, "application/json") };
            req.Headers.Add("X-Vault-Token", Token);
            using HttpResponseMessage r = await Http.SendAsync(req);
            Assert.True(r.IsSuccessStatusCode, ruta + " " + await r.Content.ReadAsStringAsync());
        }

        public DbConnection Abrir(string usuario, string clave, bool pooling = false, string marca = "")
        {
            var c = new NpgsqlConnection($"Host={Host};Port={Puerto};Database=appdb;Username={usuario};Password={clave};Pooling={pooling};Application Name={marca}");
            c.Open();
            return c;
        }

        public DbConnection Admin() => Abrir("postgres", "postgres");

        public static string? Uno(DbConnection c, string sql)
        {
            using DbCommand cmd = c.CreateCommand();
            cmd.CommandText = sql; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo de la prueba
            return cmd.ExecuteScalar()?.ToString();
        }
    }

    /// <summary>
    /// Rotacion manual y programada <b>sin conexiones huerfanas</b>, medida en el servidor: 0 sesiones
    /// de usuarios anteriores. Paridad con RotacionSinHuerfanasTest de Java.
    /// </summary>
    public sealed class RotacionE2E : IClassFixture<LabRotacion>, IDisposable
    {
        private sealed class Emisor : IProveedorCredencial, IRepositorioDescriptor
        {
            private readonly RotacionE2E _t;
            private readonly IProveedorCredencial _real;
            public Action<int> AlEmitir = _ => { };
            private int _n;
            public Emisor(RotacionE2E t)
            {
                _t = t;
                _real = new ProveedorCredencialOpenBao(t._lab.UrlBao, LabRotacion.Token, LabRotacion.Http);
            }
            public Descriptor? Buscar(string e, string r) => _t.D;
            public CredencialEfimera Obtener(Descriptor d)
            {
                CredencialEfimera c = _real.Obtener(d);
                _t._usuarios[c.Usuario] = 0;
                AlEmitir(Interlocked.Increment(ref _n));
                return c;
            }
        }

        private readonly LabRotacion _lab;
        private readonly string _empresa = "empresa-" + Guid.NewGuid().ToString("N")[..8];
        private readonly ConcurrentDictionary<string, byte> _usuarios = new();
        private readonly List<IDisposable> _abiertos = new();
        private string _rolBao = "largo";

        public RotacionE2E(LabRotacion lab) { _lab = lab; }
        public void Dispose() => _abiertos.ForEach(a => a.Dispose());

        private Descriptor D => new("d", _empresa, "lectura", "POSTGRESQL", _lab.Host, _lab.Puerto, "appdb",
            "SET_ROLE", "openbao:database/creds/" + _rolBao);
        private Concesion Concesion() => new("c", _empresa, "lectura", "ana", DateTimeOffset.UtcNow, DateTimeOffset.UtcNow.AddMinutes(15));
        private RevocadorCredencialOpenBao Revocador => new(_lab.UrlBao, LabRotacion.Token, LabRotacion.Http);

        private FuenteDatosMultiTenantPool Replica(double? drenajeSeg, double intervaloSeg = 0.2, Action<int>? alEmitir = null, bool pooling = false, IProveedorCredencial? proveedor = null)
        {
            var emisor = new Emisor(this);
            if (alEmitir != null) emisor.AlEmitir = alEmitir;
            var f = new FuenteDatosMultiTenantPool(emisor, proveedor ?? emisor, new PropagadorIdentidadPostgres(), 4,
                (d, u, s) => _lab.Abrir(u, s, pooling, Fuentes.MarcaSesion(d.Empresa, d.Fuente, d.Rol)),
                new OpcionesRotacion(_lab.Registro, Revocador, "replica", TimeSpan.FromSeconds(intervaloSeg), drenajeSeg is double s2 ? TimeSpan.FromSeconds(s2) : null));
            _abiertos.Add(f);
            return f;
        }

        private RotarCredenciales Rotacion(double? limiteSeg) => new(_lab.Registro, new Emisor(this), Revocador,
            new TerminadorSesionesAdoNet(_ => _lab.Admin()), null, limiteSeg is double s ? TimeSpan.FromSeconds(s) : null);

        private static void Leer(DbConnection c) => Assert.Equal("uno", LabRotacion.Uno(c, "select dato from t_demo where id = 1"));

        private string[] Antes() => _usuarios.Keys.ToArray();

        private int Sesiones(string[] us)
        {
            using DbConnection c = _lab.Admin();
            return int.Parse(LabRotacion.Uno(c, $"select count(*) from pg_stat_activity where usename in ('{string.Join("','", us)}') "
                + "or (usesysid is not null and usesysid not in (select oid from pg_roles) "
                + $"and application_name = '{Fuentes.MarcaSesion(_empresa, null, "lectura")}')")!); // las de otras empresas no son suyas
        }

        private int Existentes(string[] us)
        {
            using DbConnection c = _lab.Admin();
            return int.Parse(LabRotacion.Uno(c, $"select count(*) from pg_roles where rolname in ('{string.Join("','", us)}')")!);
        }

        [Fact]
        public void Bajo_carga_y_con_dos_replicas_rota_sin_errores_y_sin_sesiones_anteriores()
        {
            FuenteDatosMultiTenantPool[] replicas = { Replica(20), Replica(20) };
            var errores = new ConcurrentQueue<string>();
            int ok = 0;
            bool seguir = true;
            List<Thread> carga = Enumerable.Range(0, 12).Select(i => new Thread(() =>
            {
                while (Volatile.Read(ref seguir))
                {
                    try { using DbConnection c = replicas[i % 2].GetConnection(Concesion()); Leer(c); Interlocked.Increment(ref ok); }
                    catch (Exception e) { errores.Enqueue(e.ToString()); }
                }
            })).ToList();
            carga.ForEach(t => t.Start());
            Thread.Sleep(1500);
            for (int i = 0; i < 3; i++)
            {
                string[] antes = Antes();
                int previo = ok;
                ResultadoRotacion r = Rotacion(25).Rotar(_empresa, "lectura");
                Assert.True(r.Completa, r + string.Join("; ", r.Errores));
                Assert.True(r.Previas > 0);
                Assert.Equal(0, r.Forzadas);
                Assert.Equal(0, Sesiones(antes));
                Thread.Sleep(300);
                Assert.True(ok > previo, "la carga siguio durante la rotacion");
            }
            Volatile.Write(ref seguir, false);
            carga.ForEach(t => Assert.True(t.Join(TimeSpan.FromSeconds(40)), "hilo colgado"));
            Assert.Empty(errores);
        }

        [Fact]
        public void Una_conexion_no_devuelta_se_cierra_al_vencer_el_limite()
        {
            FuenteDatosMultiTenantPool f = Replica(1);
            DbConnection olvidada = f.GetConnection(Concesion());
            Leer(olvidada);
            string[] antes = Antes();
            ResultadoRotacion r = Rotacion(15).Rotar(_empresa, "lectura");
            Assert.True(r.Completa, r + string.Join("; ", r.Errores));
            Assert.Equal(0, Sesiones(antes));
            Assert.ThrowsAny<Exception>(() => Leer(olvidada));
            olvidada.Dispose(); // devolver tarde no altera el pool nuevo
            using DbConnection nueva = f.GetConnection(Concesion());
            Leer(nueva);
        }

        [Fact]
        public void La_sesion_de_una_replica_que_no_responde_la_corta_el_plano_de_control()
        {
            FuenteDatosMultiTenantPool muda = Replica(60, 3600);
            DbConnection enUso = muda.GetConnection(Concesion());
            Leer(enUso);
            string[] antes = Antes();
            ResultadoRotacion r = Rotacion(1).Rotar(_empresa, "lectura");
            Assert.True(r.Completa, r + string.Join("; ", r.Errores));
            Assert.Equal(1, r.Forzadas);
            Assert.Equal(0, Sesiones(antes));
            Assert.ThrowsAny<Exception>(() => Leer(enUso));
            enUso.Dispose();
            using DbConnection c = muda.GetConnection(Concesion()); // pasa sola a la generacion vigente
            Leer(c);
        }

        [Fact]
        public void Una_conexion_que_se_estaba_abriendo_no_queda_huerfana()
        {
            using var emitida = new ManualResetEventSlim();
            using var continuar = new ManualResetEventSlim();
            FuenteDatosMultiTenantPool f = Replica(5, 3600, n => { if (n == 1) { emitida.Set(); continuar.Wait(30_000); } });
            Task<string?> t = Task.Run(() => { using DbConnection c = f.GetConnection(Concesion()); return LabRotacion.Uno(c, "select current_user"); });
            Assert.True(emitida.Wait(20_000));
            string[] antes = Antes();
            Assert.True(Rotacion(5).Rotar(_empresa, "lectura").Completa);
            continuar.Set();
            Assert.True(t.Wait(40_000));
            Assert.DoesNotContain(t.Result, antes);
            Assert.Equal(0, Sesiones(antes));
            Assert.Equal(0, Existentes(antes));
        }

        [Fact]
        public void La_emergencia_corta_transacciones_en_curso_sin_esperar()
        {
            DbConnection enUso = Replica(60).GetConnection(Concesion());
            using DbTransaction tx = enUso.BeginTransaction();
            string[] antes = Antes();
            var reloj = Stopwatch.StartNew();
            ResultadoRotacion r = Rotacion(300).RotarEmergencia(_empresa, "lectura");
            Assert.True(r.Completa, r + string.Join("; ", r.Errores));
            Assert.True(reloj.Elapsed < TimeSpan.FromSeconds(10));
            Assert.Equal((0, 0), (Sesiones(antes), Existentes(antes)));
        }

        [Fact]
        public void Sin_forzar_la_transaccion_termina_tranquila_y_despues_no_queda_nada()
        {
            FuenteDatosMultiTenantPool f = Replica(null);
            DbConnection enUso = f.GetConnection(Concesion());
            DbTransaction tx = enUso.BeginTransaction();
            Leer(enUso);
            string[] antes = Antes();
            RotarCredenciales rot = Rotacion(null);

            ResultadoRotacion r = rot.Rotar(_empresa, "lectura");
            Assert.True(r.EnDrenaje, r + string.Join("; ", r.Errores));
            Assert.Equal(1, r.Restantes);
            Thread.Sleep(3000); // varios ciclos: ya cambio de pool y nadie corto la anterior
            using (DbConnection nueva = f.GetConnection(Concesion()))
            {
                Assert.DoesNotContain(LabRotacion.Uno(nueva, "select current_user"), antes);
            }
            Leer(enUso);
            tx.Commit();
            Assert.Equal(1, Sesiones(antes));
            enUso.Dispose();

            var reloj = Stopwatch.StartNew();
            while (!(r = rot.Estado(_empresa, "lectura")).Completa && reloj.Elapsed < TimeSpan.FromSeconds(15)) Thread.Sleep(250);
            Assert.True(r.Completa, r + string.Join("; ", r.Errores));
            Assert.Equal((0, 0), (Sesiones(antes), Existentes(antes)));
        }

        [Fact]
        public void Lo_pendiente_se_puede_forzar_despues_sin_afectar_a_las_conexiones_nuevas()
        {
            FuenteDatosMultiTenantPool f = Replica(null);
            DbConnection vieja = f.GetConnection(Concesion());
            using DbTransaction tx = vieja.BeginTransaction();
            Leer(vieja);
            string[] antes = Antes();
            RotarCredenciales rot = Rotacion(null);
            long g = rot.Rotar(_empresa, "lectura").Generacion;
            Thread.Sleep(1500);
            using DbConnection nueva = f.GetConnection(Concesion());
            ResultadoRotacion r = rot.ForzarCierre(_empresa, "lectura");
            Assert.True(r.Completa, r + string.Join("; ", r.Errores));
            Assert.Equal((1, g), (r.Forzadas, r.Generacion));
            Assert.Equal(0, Sesiones(antes));
            Assert.ThrowsAny<Exception>(() => Leer(vieja));
            Leer(nueva);
        }

        private sealed class Estatico : IProveedorCredencial
        {
            public CredencialEfimera Obtener(Descriptor d) =>
                new("postgres", "postgres".ToCharArray(), "", DateTimeOffset.UtcNow.AddMinutes(15));
        }

        [Fact]
        public void Una_credencial_estatica_en_uso_la_cierra_la_replica_al_forzar()
        {
            FuenteDatosMultiTenantPool f = Replica(null, proveedor: new Estatico());
            DbConnection vieja = f.GetConnection(Concesion());
            Leer(vieja);
            RotarCredenciales rot = Rotacion(null);
            Assert.True(rot.Rotar(_empresa, "lectura").EnDrenaje);
            ResultadoRotacion r = rot.ForzarCierre(_empresa, "lectura");
            Assert.True(r.Completa, r + string.Join("; ", r.Errores));
            Assert.Equal(1, r.Forzadas);
            Assert.ThrowsAny<Exception>(() => Leer(vieja));
            using DbConnection nueva = f.GetConnection(Concesion());
            Leer(nueva); // el mismo usuario sigue sirviendo
        }

        [Fact]
        public void La_programada_rota_sola_y_no_deja_sesiones_anteriores()
        {
            using (DbConnection c = Replica(5).GetConnection(Concesion())) { Leer(c); }
            string[] antes = Antes();
            var actas = new ConcurrentQueue<string>();
            using (var p = new ProgramadorRotacion(Rotacion(8), _lab.Registro, (r, e) =>
                actas.Enqueue(e != null ? e.ToString() : r!.Completa ? "completa" : r + string.Join("; ", r.Errores))))
            {
                p.Programar(_empresa, "lectura", TimeSpan.FromSeconds(2));
                Assert.True(SpinWait.SpinUntil(() => actas.Count >= 2, TimeSpan.FromSeconds(30)));
            }
            Assert.All(actas, a => Assert.Equal("completa", a));
            Assert.Equal(0, Sesiones(antes));
        }

        [Fact]
        public void El_pool_retira_cada_conexion_antes_de_que_venza_su_credencial()
        {
            _rolBao = "corto"; // TTL de 6 s
            var emisor = new Emisor(this);
            using var f = new FuenteDatosMultiTenantPool(emisor, emisor, new PropagadorIdentidadPostgres(), 1,
                (_, u, s) => _lab.Abrir(u, s)); // tambien sin rotacion configurada
            var usados = new HashSet<string?>();
            var reloj = Stopwatch.StartNew();
            while (reloj.Elapsed < TimeSpan.FromSeconds(20))
            {
                using DbConnection c = f.GetConnection(Concesion());
                Leer(c); // fallaria con la credencial vencida
                usados.Add(LabRotacion.Uno(c, "select current_user"));
                Thread.Sleep(20);
            }
            Assert.True(usados.Count >= 3, $"usuarios sucesivos: {usados.Count}");
            // Ociosa y sin nadie que la pida: la vigilancia la cierra igual antes de vencer.
            int abiertas;
            reloj.Restart();
            while ((abiertas = Sesiones(Antes())) > 0 && reloj.Elapsed < TimeSpan.FromSeconds(10))
            {
                Thread.Sleep(250); // cada sondeo abre una conexion: sin pausa satura al servidor
            }
            Assert.Equal(0, abiertas);
        }

        [Fact]
        public void Con_rotacion_se_rechaza_el_pool_interno_del_driver()
        {
            FuenteDatosMultiTenantPool f = Replica(5, pooling: true);
            Assert.Contains("Pooling=false", Assert.Throws<InvalidOperationException>(() => f.GetConnection(Concesion())).Message);
        }

        [Fact]
        public void Entiende_el_registro_escrito_por_una_replica_Java()
        {
            string id = $"{{{_empresa}\u001flectura}}";
            _lab.Db.HashSet("go:rot:uso:" + id, "abc", "7\u001fu\u001flease\u001frep-java");
            long g = _lab.Registro.Avanzar(_empresa, "lectura");
            Assert.Equal(new CredencialEnUso("abc", _empresa, "lectura", 7, "u", "lease", "rep-java"),
                Assert.Single(_lab.Registro.Anteriores(_empresa, "lectura", g)));
            Assert.Equal(g.ToString(), _lab.Db.StringGet("go:rot:gen:" + id).ToString());
            Assert.False(_lab.Registro.Registrar(new CredencialEnUso("x", _empresa, "lectura", g - 1, "u", "l", "r")));
            Assert.True(_lab.Registro.TomarTurno(_empresa, "x", TimeSpan.FromSeconds(5)));
            Assert.False(_lab.Registro.TomarTurno(_empresa, "x", TimeSpan.FromSeconds(5)));
        }
    }
}
