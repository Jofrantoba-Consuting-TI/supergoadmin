using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Data.Common;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using Jofrantoba.Go.Adapters.Cupo;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Adapters.Rotacion;
using Jofrantoba.Go.Adapters.Runtime;
using Jofrantoba.Go.Adapters.Transporte;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Jofrantoba.Go.ControlPlane.Proceso;
using Npgsql;
using StackExchange.Redis;
using Testcontainers.PostgreSql;
using Testcontainers.Redis;
using Xunit;
using Xunit.Abstractions;

namespace Jofrantoba.Go.Adapters.E2E
{
    /// <summary>
    /// Certificacion P0-04 en PostgreSQL: rotacion de credenciales <b>propias del runtime</b> bajo carga. Un pool con
    /// cupo sigue atendiendo mientras rota por generaciones, y durante la rotacion conviven dos generaciones. El drenaje
    /// ocurre dentro del cupo y ninguna transaccion se corta. La clave en claro no aparece en lo observable: los logs
    /// del motor (con <c>log_statement=all</c>), los logs y la salida de la aplicacion, Valkey (estado del plano de
    /// control) ni el verificador que guarda el motor, que es SCRAM-SHA-256. OpenBao no participa: el perfil
    /// <i>runtime-owned</i> no lo usa.
    /// <para>Se activa con <c>GO_CERT_ROTACION_CARGA=1</c>; <c>GO_CERT_ROTACION_CARGA_ROTACIONES</c> fija cuantas
    /// rotaciones hace (3 por defecto). Paridad con RotacionRuntimeCargaTest de Java.</para>
    /// </summary>
    public sealed class RotacionRuntimeCargaE2E
    {
        private const string Empresa = "empresa-rt";
        private const int Limite = 6;
        private const int Hilos = 12;
        private readonly ITestOutputHelper _salida;

        public RotacionRuntimeCargaE2E(ITestOutputHelper salida) { _salida = salida; }

        private sealed record Emitida(string Usuario, string Clave, long Cuando);

        private sealed class Repo : IRepositorioDescriptor
        {
            private readonly Descriptor _d;
            public Repo(Descriptor d) { _d = d; }
            public Descriptor? Buscar(string e, string r) => _d;
        }

        private sealed class Emisor : IProveedorCredencial
        {
            private readonly IProveedorCredencial _real;
            private readonly Action<Emitida> _alEmitir;
            public Emisor(IProveedorCredencial real, Action<Emitida> alEmitir) { _real = real; _alEmitir = alEmitir; }
            public CredencialEfimera Obtener(Descriptor d)
            {
                CredencialEfimera c = _real.Obtener(d);
                _alEmitir(new Emitida(c.Usuario, new string(c.Secreto), Stopwatch.GetTimestamp()));
                return c;
            }
        }

        /// <summary>Escribe en la salida original y, ademas, en la copia que se revisa al final.</summary>
        private sealed class Copia : TextWriter
        {
            private readonly TextWriter _original;
            private readonly StringBuilder _copia;
            public Copia(TextWriter original, StringBuilder copia) { _original = original; _copia = copia; }
            public override Encoding Encoding => _original.Encoding;
            public override void Write(char value)
            {
                _original.Write(value);
                lock (_copia) { _copia.Append(value); }
            }
            public override void Write(string? value)
            {
                _original.Write(value);
                lock (_copia) { _copia.Append(value); }
            }
        }

        private static int Rotaciones() =>
            Environment.GetEnvironmentVariable("GO_CERT_ROTACION_CARGA_ROTACIONES") is string v && v.Trim().Length > 0
                ? int.Parse(v.Trim()) : 3;

        // P0-04: rota credenciales runtime-owned bajo carga, dentro del cupo, sin cortar transacciones ni exponer la clave.
        [Fact]
        public async Task P0_04_rota_credenciales_propias_del_runtime_bajo_carga_dentro_del_cupo_y_sin_exponer_la_clave()
        {
            if (Environment.GetEnvironmentVariable("GO_CERT_ROTACION_CARGA") != "1")
            {
                _salida.WriteLine("omitida: activar con GO_CERT_ROTACION_CARGA=1");
                return;
            }
            await using PostgreSqlContainer pg = new PostgreSqlBuilder().WithImage("postgres:16-alpine")
                .WithCommand("-c", "log_statement=all", "-c", "log_connections=on").Build();
            await using RedisContainer vk = new RedisBuilder().WithImage("valkey/valkey:8.1-alpine").Build();
            await Task.WhenAll(pg.StartAsync(), vk.StartAsync());
            using ConnectionMultiplexer mux = await ConnectionMultiplexer.ConnectAsync(vk.GetConnectionString());
            IDatabase db = mux.GetDatabase();
            string adminCs = new NpgsqlConnectionStringBuilder(pg.GetConnectionString()) { Pooling = false }.ConnectionString;
            DbConnection Admin()
            {
                var cx = new NpgsqlConnection(adminCs);
                cx.Open();
                return cx;
            }
            using (DbConnection a = Admin())
            {
                foreach (string q in new[]
                {
                    "CREATE ROLE rol_app_lectura NOLOGIN",
                    "CREATE TABLE carga (id bigserial PRIMARY KEY, hilo int NOT NULL, n int NOT NULL)",
                    "GRANT SELECT, INSERT ON carga TO rol_app_lectura",
                    "GRANT USAGE ON SEQUENCE carga_id_seq TO rol_app_lectura",
                })
                {
                    Escalar(a, q);
                }
            }
            var descriptor = new Descriptor("d", Empresa, "lectura", "POSTGRESQL", pg.Hostname, pg.GetMappedPublicPort(5432),
                "postgres", "SET_ROLE", "rol_app_lectura");
            var repo = new Repo(descriptor);

            var emitidas = new ConcurrentQueue<Emitida>();
            var problemas = new ConcurrentQueue<string>();
            var logApp = new StringBuilder();
            var traza = new TextWriterTraceListener(new Copia(TextWriter.Null, logApp));
            Trace.Listeners.Add(traza);
            TextWriter outOriginal = Console.Out, errOriginal = Console.Error;
            Console.SetOut(new Copia(outOriginal, logApp));
            Console.SetError(new Copia(errOriginal, logApp));

            var registro = new RegistroGeneracionValkey(db, "go:");
            var revocador = new RevocadorCredencialRuntimePostgres(() => new NpgsqlConnection(adminCs));
            ControlCuposValkey control = new ControlCuposValkey(db, Limite, "go:", TimeSpan.FromSeconds(3)).ReteniendoInciertos();
            control.DeclararLibroNuevo();
            var terminador = new TerminadorSesionesAdoNet(_ => Admin());
            var rotacion = new RotarCredenciales(registro, repo, revocador, terminador, null, TimeSpan.FromSeconds(30));
            var proveedor = new Emisor(new ProveedorCredencialRuntimePostgres(() => new NpgsqlConnection(adminCs),
                TimeSpan.FromMinutes(15), 2), e =>
            {
                emitidas.Enqueue(e);
                RevisarVerificador(Admin, e, problemas);
            });

            bool seguir = true;
            int ok = 0, maximo = 0, convivencias = 0;
            var errores = new ConcurrentQueue<string>();
            HashSet<string>? rotando = null; // generacion anterior, mientras rota
            long desde = long.MaxValue;
            var hilos = new List<Thread>();
            var actas = new List<ResultadoRotacion>();
            try
            {
                using var fuente = new FuenteDatosMultiTenantPool(repo, proveedor, new PropagadorIdentidadPostgres(), Limite,
                    BordeBd.Abridor((_, cs) => new NpgsqlConnection(cs), ModoTransporte.Plano, null),
                    new OpcionesRotacion(registro, revocador, "replica-rt", TimeSpan.FromMilliseconds(200), null),
                    new OpcionesCupo(control, TimeSpan.FromSeconds(10)));
                using IDisposable conciliador = new ConciliadorCupos(control, repo, terminador).Programar(TimeSpan.FromSeconds(1));
                try
                {
                    for (int i = 0; i < Hilos; i++)
                    {
                        int hilo = i;
                        var t = new Thread(() =>
                        {
                            int n = 0;
                            while (Volatile.Read(ref seguir))
                            {
                                try
                                {
                                    Transaccion(fuente, hilo, n++);
                                    Interlocked.Increment(ref ok);
                                }
                                catch (Exception e)
                                {
                                    errores.Enqueue(e.GetType().Name + ": " + e.Message);
                                }
                            }
                        });
                        t.Start();
                        hilos.Add(t);
                    }
                    var muestreo = new Thread(() =>
                    {
                        while (Volatile.Read(ref seguir))
                        {
                            try
                            {
                                List<string> activos = Activos(Admin);
                                int n = activos.Count;
                                int m;
                                while (n > (m = Volatile.Read(ref maximo)) && Interlocked.CompareExchange(ref maximo, n, m) != m) { }
                                HashSet<string>? anteriores = Volatile.Read(ref rotando);
                                if (anteriores != null)
                                {
                                    long d0 = Interlocked.Read(ref desde);
                                    var nuevos = emitidas.Where(e => e.Cuando >= d0).Select(e => e.Usuario).ToHashSet();
                                    if (activos.Any(anteriores.Contains) && activos.Any(nuevos.Contains))
                                    {
                                        Interlocked.Increment(ref convivencias);
                                    }
                                }
                                Thread.Sleep(10);
                            }
                            catch (Exception e)
                            {
                                problemas.Enqueue("muestreo: " + e.Message);
                            }
                        }
                    });
                    muestreo.Start();
                    hilos.Add(muestreo);
                    Thread.Sleep(2000);
                    for (int i = 0; i < Rotaciones(); i++)
                    {
                        var antes = new HashSet<string>(Activos(Admin));
                        antes.UnionWith(emitidas.Select(e => e.Usuario));
                        int previo = Volatile.Read(ref ok);
                        Interlocked.Exchange(ref desde, Stopwatch.GetTimestamp());
                        Volatile.Write(ref rotando, antes);
                        ResultadoRotacion r = rotacion.Rotar(Empresa, "lectura");
                        Thread.Sleep(300);
                        Volatile.Write(ref rotando, null);
                        actas.Add(r);
                        Assert.True(r.Completa, r.ToString());
                        Assert.True(r.Previas > 0, "habia conexiones que rotar: " + r);
                        Assert.Equal(0, r.Forzadas); // el drenaje no corto nada
                        Assert.Equal(0, Contar(Admin, "SELECT count(*) FROM pg_stat_activity WHERE usename = ANY (@u)", antes));
                        Assert.Equal(0, Contar(Admin, "SELECT count(*) FROM pg_roles WHERE rolname = ANY (@u)", antes));
                        Assert.True(Volatile.Read(ref ok) > previo, "la carga siguio durante la rotacion");
                        Thread.Sleep(1500);
                    }
                }
                finally // la carga se detiene antes de cerrar la fuente: cerrarla no es cortar transacciones
                {
                    Volatile.Write(ref seguir, false);
                    hilos.ForEach(t => t.Join(30_000));
                }
            }
            finally
            {
                Volatile.Write(ref seguir, false);
                Trace.Listeners.Remove(traza);
                Console.SetOut(outOriginal);
                Console.SetError(errOriginal);
            }

            long filas;
            using (DbConnection a = Admin()) { filas = Convert.ToInt64(Escalar(a, "SELECT count(*) FROM carga")); }
            var (logOut, logErr) = await pg.GetLogsAsync();
            string logMotor = logOut + logErr;
            string estadoValkey = VolcarValkey(mux, db);
            string logAplicacion;
            lock (logApp) { logAplicacion = logApp.ToString(); }
            List<string> claves = emitidas.Select(e => e.Clave).ToList();
            int enLogMotor = claves.Count(logMotor.Contains);
            int enLogApp = claves.Count(logAplicacion.Contains);
            int enValkey = claves.Count(estadoValkey.Contains);
            bool pasa = errores.IsEmpty && problemas.IsEmpty && filas == ok && maximo <= Limite && convivencias > 0
                && enLogMotor == 0 && enLogApp == 0 && enValkey == 0;
            _salida.WriteLine($"[GO-ROTACION-RT] PostgreSQL · rotaciones {actas.Count} · transacciones {ok} (filas {filas}) · "
                + $"errores {errores.Count} · maximo en la BD {maximo}/{Limite} · muestras con dos generaciones {convivencias} · "
                + $"credenciales emitidas {claves.Count} · claves en log del motor/app/Valkey {enLogMotor}/{enLogApp}/{enValkey}");
            _salida.WriteLine($"RESULTADO {(pasa ? "PASS" : "FAIL")} rotacion-carga-runtime postgresql (.NET)");

            Assert.Empty(errores.Take(5)); // ninguna transaccion se corto
            Assert.Empty(problemas);
            Assert.Equal(ok, filas); // cada transaccion confirmada quedo escrita
            Assert.True(maximo <= Limite, $"sesiones en la BD: {maximo} con cupo {Limite}");
            Assert.True(convivencias > 0, "conviven dos generaciones durante la rotacion");
            Assert.Contains("CREATE ROLE", logMotor); // el log del motor registra las sentencias: la busqueda no es en vano
            Assert.Contains("SCRAM-SHA-256$", logMotor);
            Assert.Equal(0, enLogMotor); // claves en claro en el log del motor
            Assert.Equal(0, enLogApp); // claves en claro en los logs de la aplicacion
            Assert.Equal(0, enValkey); // claves en claro en Valkey (plano de control)
            Assert.NotEmpty(claves);
        }

        private static void Transaccion(FuenteDatosMultiTenantPool fuente, int hilo, int n)
        {
            using DbConnection c = fuente.GetConnection(new Concesion("c", Empresa, "lectura", "ana@" + Empresa,
                DateTimeOffset.UtcNow, DateTimeOffset.UtcNow.AddHours(1)));
            using DbTransaction tx = c.BeginTransaction();
            using (DbCommand k = c.CreateCommand())
            {
                k.Transaction = tx;
                k.CommandText = "INSERT INTO carga (hilo, n) VALUES (@h, @n)";
                Parametro(k, "h", hilo);
                Parametro(k, "n", n);
                k.ExecuteNonQuery();
            }
            using (DbCommand k = c.CreateCommand())
            {
                k.Transaction = tx;
                k.CommandText = "SELECT pg_sleep(0.2)"; // transaccion larga: durante la rotacion hay prestamos de la anterior
                k.ExecuteNonQuery();
            }
            tx.Commit();
        }

        private static void Parametro(DbCommand k, string nombre, object valor)
        {
            DbParameter p = k.CreateParameter();
            p.ParameterName = nombre;
            p.Value = valor;
            k.Parameters.Add(p);
        }

        /// <summary>El motor guarda el verificador SCRAM y nunca la clave (P0-04).</summary>
        private static void RevisarVerificador(Func<DbConnection> admin, Emitida e, ConcurrentQueue<string> problemas)
        {
            try
            {
                using DbConnection a = admin();
                using var k = new NpgsqlCommand("SELECT rolpassword FROM pg_authid WHERE rolname = @u", (NpgsqlConnection)a);
                k.Parameters.AddWithValue("u", e.Usuario);
                string? v = k.ExecuteScalar() as string;
                if (v == null || !v.StartsWith("SCRAM-SHA-256$", StringComparison.Ordinal) || v.Contains(e.Clave, StringComparison.Ordinal))
                {
                    problemas.Enqueue("verificador inesperado para " + e.Usuario);
                }
            }
            catch (Exception x)
            {
                problemas.Enqueue("no se pudo leer el verificador de " + e.Usuario + ": " + x.Message);
            }
        }

        private static List<string> Activos(Func<DbConnection> admin)
        {
            var r = new List<string>();
            using DbConnection a = admin();
            using DbCommand k = a.CreateCommand();
            k.CommandText = @"SELECT usename FROM pg_stat_activity WHERE usename LIKE 'go\_rt\_%'";
            using DbDataReader rd = k.ExecuteReader();
            while (rd.Read())
            {
                r.Add(rd.GetString(0));
            }
            return r;
        }

        private static int Contar(Func<DbConnection> admin, string sql, IEnumerable<string> usuarios)
        {
            using DbConnection a = admin();
            using var k = new NpgsqlCommand(sql, (NpgsqlConnection)a);
            k.Parameters.AddWithValue("u", usuarios.ToArray());
            return Convert.ToInt32(k.ExecuteScalar());
        }

        private static object? Escalar(DbConnection a, string q)
        {
            using DbCommand k = a.CreateCommand();
            k.CommandText = q; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo de la prueba
            return k.ExecuteScalar();
        }

        /// <summary>Todo lo que hay en Valkey, como texto: cupo, sesiones anotadas, generaciones y credenciales en uso.</summary>
        private static string VolcarValkey(ConnectionMultiplexer mux, IDatabase db)
        {
            var b = new StringBuilder();
            IServer servidor = mux.GetServer(mux.GetEndPoints()[0]);
            foreach (RedisKey k in servidor.Keys(pattern: "*"))
            {
                b.Append(k).Append('\n');
                switch (db.KeyType(k))
                {
                    case RedisType.String: b.Append(db.StringGet(k)); break;
                    case RedisType.Hash: b.Append(string.Join(",", db.HashGetAll(k).Select(x => x.Name + "=" + x.Value))); break;
                    case RedisType.SortedSet: b.Append(string.Join(",", db.SortedSetRangeByRank(k))); break;
                    case RedisType.Set: b.Append(string.Join(",", db.SetMembers(k))); break;
                    case RedisType.List: b.Append(string.Join(",", db.ListRange(k))); break;
                    default: b.Append('?'); break;
                }
                b.Append('\n');
            }
            return b.ToString();
        }
    }
}
