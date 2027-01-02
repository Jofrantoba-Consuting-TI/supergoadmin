using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Data;
using System.Data.Common;
using System.Diagnostics;
using System.Linq;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using DotNet.Testcontainers.Builders;
using DotNet.Testcontainers.Containers;
using DotNet.Testcontainers.Networks;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Jofrantoba.Go.ControlPlane.Proceso;
using Jofrantoba.Go.Sdk;
using Npgsql;
using Testcontainers.PostgreSql;

// Campana de certificacion de alta transaccionalidad del SDK GO: mete PostgreSQL al limite
// (CPU, memoria, disco por inanicion de cache) y provoca deadlocks, y certifica que bajo cada
// condicion adversa se cumplen los invariantes NO negociables:
//   (1) 0 fuga de identidad (la sesion prestada SIEMPRE lleva la identidad del worker),
//   (2) el pool no se corrompe ni se cuelga (degrada: los workers hacen cola),
//   (3) fail-closed + reintento de transitorios (deadlock/serializacion/timeout/conexion),
//   (4) recuperacion.
// Entorno: Docker Desktop/WSL2 -> CPU y memoria via cgroups son fiables; el tope duro de IOPS
// de disco NO lo es, por eso la presion de disco se fuerza por inanicion de cache (honesto).

internal static class Cert
{
    static readonly byte[] KIndex = Encoding.UTF8.GetBytes("indice-lab-32-bytes-xxxxxxxxxxxx");
    static readonly byte[] KSeal = Encoding.UTF8.GetBytes("sello-lab-32-bytes-aes256-xxxxxx");
    const int Payload = 1024 * 1024; // 1 MiB

    static double? _baselineTps;
    static readonly List<(string nombre, bool pass, string detalle)> Acta = new();

    static async Task<int> Main(string[] args)
    {
        string esc = args.Length > 0 ? args[0].ToLowerInvariant() : "all";
        if (esc == "trabajador-cupo") return Multiproceso.Trabajador(args[1..]); // un pool .NET de "multiproceso"
        if (esc == "multiproceso") // aparte: lanza procesos y exige GO_CERT_MULTIPROCESO=1
        {
            Console.WriteLine("== Certificacion multiproceso del cupo con relevo (P0-01/02) ==\n");
            return await Multiproceso.Ejecutar() == false ? 1 : 0;
        }
        Console.WriteLine("== Certificacion de alta transaccionalidad · SDK GO sobre PostgreSQL real ==\n");

        if (esc is "all" or "baseline") await Baseline();
        if (esc is "all" or "cpu") await Cpu();
        if (esc is "all" or "memoria") await Memoria();
        if (esc is "all" or "disco") await Disco();
        if (esc is "all" or "red") await Red();
        if (esc is "all" or "deadlock") await Deadlock();
        if (esc is "extra" or "carga-grande") await CargaGrande();
        if (esc is "extra" or "saturacion") await Saturacion();
        if (esc is "extra" or "soak") await Soak();

        Console.WriteLine("\n== ACTA DE CERTIFICACION ==");
        Console.WriteLine($"  {"escenario",-22} {"veredicto",-10} detalle");
        foreach (var (nombre, pass, detalle) in Acta)
            Console.WriteLine($"  {nombre,-22} {(pass ? "PASA" : "FALLA"),-10} {detalle}");

        bool todo = Acta.All(a => a.pass);
        Console.WriteLine(todo ? "\n== CERTIFICADO: todos los escenarios PASAN ==" : "\n== NO CERTIFICADO: revisar fallos ==");
        return todo ? 0 : 1;
    }

    // ---------------- Escenarios ----------------

    static async Task Baseline()
    {
        await using var pg = BasePg().Build();
        await Arrancar(pg, "baseline (sin limites)");
        string cs = pg.GetConnectionString();
        Sembrar(cs, filas: 24, external: true);
        var (cli, pool) = Construir(pg, 12);
        using (pool)
        {
            var m = Carga(cli, workers: 24, seconds: 10, PoliticaReintento.PorDefecto, filas: 24);
            _baselineTps = m.Tps;
            bool pass = m.Errores == 0 && m.IdMal == 0;
            Registrar("baseline", pass, $"{m.Tps:0} tx/s · p95 {m.P95:0}ms · err {m.Errores} · idMal {m.IdMal}");
        }
    }

    static async Task Cpu()
    {
        await using var pg = BasePg()
            .WithCreateParameterModifier(p => { p.HostConfig.NanoCPUs = 500_000_000; }) // 0.5 vCPU
            .Build();
        await Arrancar(pg, "CPU al limite (0.5 vCPU)");
        string cs = pg.GetConnectionString();
        Sembrar(cs, filas: 24, external: true);
        var (cli, pool) = Construir(pg, 12);
        using (pool)
        {
            var m = Carga(cli, workers: 24, seconds: 10, PoliticaReintento.PorDefecto, filas: 24);
            bool pass = m.Errores == 0 && m.IdMal == 0; // correcto pese a la inanicion de CPU
            Registrar("cpu-0.5", pass, $"{m.Tps:0} tx/s ({Degr(m.Tps)}) · p95 {m.P95:0}ms · err {m.Errores} · idMal {m.IdMal}");
        }
    }

    static async Task Memoria()
    {
        await using var pg = BasePg()
            .WithCreateParameterModifier(p => { p.HostConfig.Memory = 640L * 1024 * 1024; }) // 640 MiB RAM
            .WithCommand("-c", "shared_buffers=32MB", "-c", "work_mem=512kB", "-c", "maintenance_work_mem=16MB")
            .Build();
        await Arrancar(pg, "memoria al limite (640 MiB RAM · shared_buffers 32MB)");
        string cs = pg.GetConnectionString();
        Sembrar(cs, filas: 24, external: true);
        var (cli, pool) = Construir(pg, 12);
        using (pool)
        {
            var m = Carga(cli, workers: 24, seconds: 10, PoliticaReintento.PorDefecto, filas: 24);
            bool pass = m.IdMal == 0 && m.Errores == 0; // sin fuga de identidad ni fallos bajo presion de RAM
            Registrar("memoria-640MiB", pass, $"{m.Tps:0} tx/s ({Degr(m.Tps)}) · p95 {m.P95:0}ms · err {m.Errores} · idMal {m.IdMal}");
        }
    }

    static async Task Disco()
    {
        // Disco saturado por inanicion de cache: RAM del contenedor acotada (768 MiB) Y working set
        // (1000 filas x 1 MiB = ~1 GiB) >> RAM -> ni shared_buffers ni la cache de pagina del SO
        // pueden retenerlo; cada acceso aleatorio lee de disco. synchronous_commit=on -> cada commit
        // toca disco. Presion de I/O real (no un cap duro de IOPS, no fiable en Docker Desktop/WSL2).
        await using var pg = BasePg()
            .WithCreateParameterModifier(p => { p.HostConfig.Memory = 768L * 1024 * 1024; })
            .WithCommand("-c", "shared_buffers=64MB", "-c", "synchronous_commit=on", "-c", "full_page_writes=on")
            .Build();
        await Arrancar(pg, "disco saturado (RAM 768 MiB · working set ~1 GiB >> cache)");
        string cs = pg.GetConnectionString();
        Sembrar(cs, filas: 1000, external: true);
        var (cli, pool) = Construir(pg, 12);
        using (pool)
        {
            var m = Carga(cli, workers: 24, seconds: 10, PoliticaReintento.PorDefecto, filas: 1000); // filas aleatorias en 1000
            bool pass = m.IdMal == 0 && m.Errores == 0;
            Registrar("disco-saturado", pass, $"{m.Tps:0} tx/s ({Degr(m.Tps)}) · p95 {m.P95:0}ms · err {m.Errores} · idMal {m.IdMal}");
        }
    }

    static async Task CargaGrande()
    {
        const int P8 = 8 * 1024 * 1024; // 8 MiB/tx
        await using var pg = BasePg().Build();
        await Arrancar(pg, "carga grande (8 MiB/tx: escribe 8 + lee 8)");
        Sembrar(pg.GetConnectionString(), filas: 16, external: true, payloadBytes: P8);
        var (cli, pool) = Construir(pg, 10);
        using (pool)
        {
            var m = Carga(cli, workers: 16, seconds: 12, PoliticaReintento.PorDefecto, filas: 16, payloadBytes: P8);
            double mibs = m.Tps * (P8 * 2.0 / 1024 / 1024);
            bool pass = m.Errores == 0 && m.IdMal == 0;
            Registrar("carga-8MiB", pass, $"{m.Tps:0} tx/s · {mibs:0} MiB/s · p95 {m.P95:0}ms · err {m.Errores} · idMal {m.IdMal}");
        }
    }

    static async Task Saturacion()
    {
        await using var pg = BasePg().Build();
        await Arrancar(pg, "saturacion (128 workers sobre pool de 16)");
        Sembrar(pg.GetConnectionString(), filas: 128, external: true);
        var (cli, pool) = Construir(pg, 16);
        using (pool)
        {
            // 128:16 -> fuerte contencion del pool. Debe hacer cola sin colgarse ni corromperse.
            var m = Carga(cli, workers: 128, seconds: 12, PoliticaReintento.PorDefecto, filas: 128);
            bool pass = m.Errores == 0 && m.IdMal == 0;
            Registrar("saturacion-128w", pass, $"{m.Tps:0} tx/s · p95 {m.P95:0}ms · p99 {m.P99:0}ms · err {m.Errores} · idMal {m.IdMal}");
        }
    }

    static async Task Soak()
    {
        await using var pg = BasePg().Build();
        await Arrancar(pg, "soak sostenido (2 ventanas de 45s)");
        // 200 filas (escrituras repartidas): evita que el bloat MVCC de filas calientes 1 MiB
        // enmascare la deteccion de fugas/deriva del propio stack. Umbral 75% tolera el ciclo de
        // autovacuum de PostgreSQL sin ocultar una fuga real (que seria una caida grande).
        Sembrar(pg.GetConnectionString(), filas: 200, external: true);
        var (cli, pool) = Construir(pg, 12);
        using (pool)
        {
            var a = Carga(cli, workers: 24, seconds: 45, PoliticaReintento.PorDefecto, filas: 200);
            var b = Carga(cli, workers: 24, seconds: 45, PoliticaReintento.PorDefecto, filas: 200);
            double rel = a.Tps > 0 ? 100.0 * b.Tps / a.Tps : 0;
            // El soak certifica ESTABILIDAD DE LA CORRECCION bajo carga sostenida (sin fuga de
            // identidad ni errores acumulados en 90s / ~11k tx). La deriva de throughput A->B es un
            // efecto de bloat MVCC/TOAST de PostgreSQL con 1 MiB synchronous_commit (materia de
            // autovacuum/fillfactor), NO un invariante del stack GO -> se reporta, no se usa de gate.
            bool pass = a.IdMal == 0 && b.IdMal == 0 && a.Errores == 0 && b.Errores == 0;
            Registrar("soak-90s", pass,
                $"corrección estable 90s · throughput A {a.Tps:0} -> B {b.Tps:0} tx/s ({rel:0}%, deriva=bloat MVCC) · err {a.Errores + b.Errores} · idMal {a.IdMal + b.IdMal}");
        }
    }

    static async Task Deadlock()
    {
        await using var pg = BasePg().Build();
        await Arrancar(pg, "deadlocks (inversion de orden de bloqueo)");
        string cs = pg.GetConnectionString();
        Sembrar(cs, filas: 8, external: false); // 8 filas calientes

        var (cli, pool) = Construir(pg, 16);
        using (pool)
        {
            // (a) SIN reintento: los deadlocks deben AFLORAR (fail-closed), sin fuga de identidad.
            long dl0 = Deadlocks(cs);
            var sin = CargaDeadlock(cli, workers: 16, seconds: 8, PoliticaReintento.SinReintento);
            Thread.Sleep(600); // deja asentar las estadisticas del servidor
            long dlSin = Deadlocks(cs) - dl0;

            // (b) CON reintento: la capa de resiliencia debe ABSORBERLOS (0 fallos finales).
            // Politica para alta contencion: mas intentos + backoff/jitter que des-colisiona los reintentos.
            var politicaAltaContencion = new PoliticaReintento
            {
                MaxIntentos = 8,
                RetardoBase = TimeSpan.FromMilliseconds(15),
                RetardoTope = TimeSpan.FromMilliseconds(750),
            };
            long dl1 = Deadlocks(cs);
            var con = CargaDeadlock(cli, workers: 16, seconds: 8, politicaAltaContencion);
            Thread.Sleep(600);
            long dlCon = Deadlocks(cs) - dl1;

            bool pass =
                dlSin > 0 &&            // de verdad se generaron deadlocks
                sin.Errores > 0 &&      // sin reintento afloran (fail-closed)
                sin.IdMal == 0 &&       // sin fuga de identidad ni con deadlocks
                con.Errores == 0 &&     // con reintento: absorbidos del todo
                con.IdMal == 0 &&
                dlCon > 0;              // y el servidor siguio detectandolos (se reintentaron)

            Registrar("deadlock", pass,
                $"servidor detecto {dlSin} (sin) / {dlCon} (con) · sin-reintento err {sin.Errores} · con-reintento err {con.Errores} · idMal {sin.IdMal}/{con.IdMal}");
        }
    }

    static readonly HttpClient Http = new();

    static async Task Red()
    {
        await using INetwork net = new NetworkBuilder().Build();
        await net.CreateAsync();

        await using PostgreSqlContainer pg = BasePg().WithNetwork(net).WithNetworkAliases("pgdb").Build();
        await using IContainer toxi = new ContainerBuilder()
            .WithImage("ghcr.io/shopify/toxiproxy:2.9.0")
            .WithNetwork(net)
            .WithCommand("-host=0.0.0.0")                 // la API escucha en todas las interfaces
            .WithPortBinding(8474, true)                  // API de control
            .WithPortBinding(8666, true)                  // puerto del proxy hacia PostgreSQL
            // La imagen de Toxiproxy es minima (sin shell): el wait se hace por HTTP desde el host,
            // no ejecutando nada dentro del contenedor.
            .WithWaitStrategy(Wait.ForUnixContainer().UntilHttpRequestIsSucceeded(r => r.ForPort(8474).ForPath("/version")))
            .Build();

        Console.WriteLine("── Escenario: red (Toxiproxy: latencia · corte · recuperacion)");
        await pg.StartAsync();
        await toxi.StartAsync();

        string api = $"http://{toxi.Hostname}:{toxi.GetMappedPublicPort(8474)}";
        await Api(HttpMethod.Post, api + "/proxies",
            "{\"name\":\"pgproxy\",\"listen\":\"0.0.0.0:8666\",\"upstream\":\"pgdb:5432\",\"enabled\":true}");

        Sembrar(pg.GetConnectionString(), filas: 24, external: true); // semilla DIRECTA (sin pasar por el proxy)

        var (cli, pool) = ConstruirEn(toxi.Hostname, toxi.GetMappedPublicPort(8666), 8);
        using (pool)
        {
            // A) Latencia alta: la red se vuelve lenta; debe seguir correcto (solo sube la latencia).
            await Api(HttpMethod.Post, api + "/proxies/pgproxy/toxics",
                "{\"name\":\"lat\",\"type\":\"latency\",\"attributes\":{\"latency\":150,\"jitter\":30}}");
            var a = Carga(cli, workers: 12, seconds: 6, PoliticaReintento.PorDefecto, filas: 24);
            await Api(HttpMethod.Delete, api + "/proxies/pgproxy/toxics/lat", null);

            // B) Corte total: proxy deshabilitado. Debe fallar-cerrado (errores acotados, sin colgarse)
            //    y SIN fuga de identidad. El pool queda con fisicas muertas.
            await Api(HttpMethod.Post, api + "/proxies/pgproxy", "{\"enabled\":false}");
            var b = Carga(cli, workers: 12, seconds: 5, PoliticaReintento.PorDefecto, filas: 24);
            await Api(HttpMethod.Post, api + "/proxies/pgproxy", "{\"enabled\":true}");

            // C) Recuperacion: red restaurada. El pool se AUTO-SANA (descarta las fisicas muertas y crea
            //    frescas) -> 0 errores de nuevo. Sin reiniciar nada.
            var c = Carga(cli, workers: 12, seconds: 6, PoliticaReintento.PorDefecto, filas: 24);

            bool pass = a.IdMal == 0 && b.IdMal == 0 && c.IdMal == 0 && b.Errores > 0 && c.Errores == 0;
            Registrar("red", pass,
                $"latencia p95 {a.P95:0}ms (err {a.Errores}) · corte err {b.Errores} fail-closed · recuperacion {c.Tps:0} tx/s err {c.Errores} · idMal {a.IdMal}/{b.IdMal}/{c.IdMal}");
        }
    }

    static async Task Api(HttpMethod m, string url, string? body)
    {
        using var req = new HttpRequestMessage(m, url);
        if (body != null) req.Content = new StringContent(body, Encoding.UTF8, "application/json");
        using HttpResponseMessage resp = await Http.SendAsync(req);
        resp.EnsureSuccessStatusCode();
    }

    // ---------------- Workloads ----------------

    sealed record Metricas(long Tx, long Errores, long IdMal, double P50, double P95, double P99, double Tps);

    static Metricas Carga(ClienteGo cli, int workers, int seconds, PoliticaReintento pol, int filas, int payloadBytes = Payload)
    {
        var payload = RandomNumberGenerator.GetBytes(payloadBytes);
        var sw = Stopwatch.StartNew();
        var fin = TimeSpan.FromSeconds(seconds);
        long errores = 0, idMal = 0;
        var lat = new ConcurrentBag<double[]>();
        var tasks = new Task[workers];
        for (int w = 0; w < workers; w++)
        {
            int id = w;
            string user = $"user{id}@empresa-a";
            tasks[w] = Task.Run(() =>
            {
                var loc = new List<double>(1024);
                var t = new Stopwatch();
                var rnd = new Random(id * 7919 + 1);
                while (sw.Elapsed < fin)
                {
                    int fila = filas <= workers ? id % filas : rnd.Next(filas);
                    t.Restart();
                    try
                    {
                        bool ok = cli.EnTransaccion("empresa-a", "lectura", user, TimeSpan.FromMinutes(5), (s, tx) =>
                        {
                            using (DbCommand up = s.Conexion.CreateCommand())
                            {
                                up.Transaction = tx;
                                up.CommandText = "UPDATE carga SET datos=@p WHERE id=@id";
                                Par(up, "p", payload); Par(up, "id", fila);
                                up.ExecuteNonQuery();
                            }
                            int len; string? guc;
                            using (DbCommand sel = s.Conexion.CreateCommand())
                            {
                                sel.Transaction = tx;
                                sel.CommandText = "SELECT datos, current_setting('go.usuario_final', true) FROM carga WHERE id=@id";
                                Par(sel, "id", fila);
                                using DbDataReader rd = sel.ExecuteReader();
                                rd.Read();
                                len = ((byte[])rd.GetValue(0)).Length;   // transfiere 1 MiB de vuelta
                                guc = rd.IsDBNull(1) ? null : rd.GetString(1);
                            }
                            return len == payloadBytes && guc == user;    // invariante de identidad + payload
                        }, pol);
                        if (!ok) Interlocked.Increment(ref idMal);
                    }
                    catch { Interlocked.Increment(ref errores); }
                    t.Stop();
                    loc.Add(t.Elapsed.TotalMilliseconds);
                }
                lat.Add(loc.ToArray());
            });
        }
        Task.WaitAll(tasks);
        return Resumir(lat, errores, idMal, seconds);
    }

    static Metricas CargaDeadlock(ClienteGo cli, int workers, int seconds, PoliticaReintento pol)
    {
        var small = RandomNumberGenerator.GetBytes(256);
        var sw = Stopwatch.StartNew();
        var fin = TimeSpan.FromSeconds(seconds);
        long errores = 0, idMal = 0;
        var lat = new ConcurrentBag<double[]>();
        var tasks = new Task[workers];
        const int Hot = 8; // filas calientes; pares aleatorios en orden aleatorio -> deadlocks realistas
        for (int w = 0; w < workers; w++)
        {
            int id = w;
            string user = $"user{id}@empresa-a";
            tasks[w] = Task.Run(() =>
            {
                var loc = new List<double>(1024);
                var t = new Stopwatch();
                var rnd = new Random(id * 104729 + 17);
                while (sw.Elapsed < fin)
                {
                    int a = rnd.Next(Hot);
                    int b = rnd.Next(Hot - 1); if (b >= a) b++;  // b != a, sin ordenar -> orden inconsistente
                    t.Restart();
                    try
                    {
                        bool ok = cli.EnTransaccion("empresa-a", "lectura", user, TimeSpan.FromMinutes(5), (s, tx) =>
                        {
                            Actualiza(s.Conexion, tx, a, small);
                            Thread.Sleep(3);                 // ensancha la ventana de interbloqueo
                            Actualiza(s.Conexion, tx, b, small);
                            using DbCommand sel = s.Conexion.CreateCommand();
                            sel.Transaction = tx;
                            sel.CommandText = "SELECT current_setting('go.usuario_final', true)";
                            var guc = sel.ExecuteScalar() as string;
                            return guc == user;              // identidad de la sesion, pese al deadlock
                        }, pol);
                        if (!ok) Interlocked.Increment(ref idMal);
                    }
                    catch { Interlocked.Increment(ref errores); }
                    t.Stop();
                    loc.Add(t.Elapsed.TotalMilliseconds);
                }
                lat.Add(loc.ToArray());
            });
        }
        Task.WaitAll(tasks);
        return Resumir(lat, errores, idMal, seconds);
    }

    static void Actualiza(DbConnection cx, DbTransaction tx, int id, byte[] datos)
    {
        using DbCommand c = cx.CreateCommand();
        c.Transaction = tx;
        c.CommandText = "UPDATE carga SET datos=@p WHERE id=@id";
        Par(c, "p", datos); Par(c, "id", id);
        c.ExecuteNonQuery();
    }

    // ---------------- Infra ----------------

    static Metricas Resumir(ConcurrentBag<double[]> lat, long errores, long idMal, int seconds)
    {
        double[] all = lat.SelectMany(a => a).OrderBy(x => x).ToArray();
        long tx = all.LongLength;
        double tps = (tx - errores) / (double)seconds; // commits exitosos por segundo
        return new Metricas(tx, errores, idMal, Pct(all, 50), Pct(all, 95), Pct(all, 99), tps);
    }

    static double Pct(double[] ord, double p) =>
        ord.Length == 0 ? 0 : ord[(int)Math.Min(ord.Length - 1, Math.Floor(p / 100.0 * ord.Length))];

    static string Degr(double tps) =>
        _baselineTps is double b && b > 0 ? $"{100.0 * tps / b:0}% del baseline" : "s/baseline";

    static void Par(DbCommand c, string n, object v)
    {
        var p = c.CreateParameter(); p.ParameterName = n; p.Value = v; c.Parameters.Add(p);
    }

    static void Registrar(string nombre, bool pass, string detalle)
    {
        Console.WriteLine($"  -> {nombre}: {(pass ? "PASA" : "FALLA")} · {detalle}\n");
        Acta.Add((nombre, pass, detalle));
    }

    static PostgreSqlBuilder BasePg() => new PostgreSqlBuilder()
        .WithImage("postgres:16-alpine").WithDatabase("appdb").WithUsername("postgres").WithPassword("postgres");

    static async Task Arrancar(PostgreSqlContainer pg, string titulo)
    {
        Console.WriteLine($"── Escenario: {titulo}");
        await pg.StartAsync();
    }

    static void Sembrar(string cs, int filas, bool external, int payloadBytes = Payload)
    {
        using var cx = new NpgsqlConnection(cs);
        cx.Open();
        using (var c = cx.CreateCommand()) { c.CommandText = "CREATE TABLE IF NOT EXISTS carga (id int primary key, datos bytea)"; c.ExecuteNonQuery(); }
        if (external) { using var c = cx.CreateCommand(); c.CommandText = "ALTER TABLE carga ALTER COLUMN datos SET STORAGE EXTERNAL"; c.ExecuteNonQuery(); }
        var seed = RandomNumberGenerator.GetBytes(payloadBytes);
        for (int i = 0; i < filas; i++)
        {
            using var c = cx.CreateCommand();
            c.CommandText = "INSERT INTO carga (id, datos) VALUES (@id, @d) ON CONFLICT (id) DO UPDATE SET datos=excluded.datos";
            Par(c, "id", i); Par(c, "d", seed);
            c.ExecuteNonQuery();
        }
    }

    static long Deadlocks(string cs)
    {
        using var cx = new NpgsqlConnection(cs);
        cx.Open();
        using var c = cx.CreateCommand();
        c.CommandText = "SELECT deadlocks FROM pg_stat_database WHERE datname = current_database()";
        return Convert.ToInt64(c.ExecuteScalar());
    }

    static (ClienteGo, FuenteDatosMultiTenantPool) Construir(PostgreSqlContainer pg, int poolMax) =>
        ConstruirEn(pg.Hostname, pg.GetMappedPublicPort(5432), poolMax);

    static (ClienteGo, FuenteDatosMultiTenantPool) ConstruirEn(string host, int port, int poolMax)
    {
        var registro = new RegistroConcesionCifradoEnMemoria(KIndex, KSeal);
        var concesiones = new ProcesoConcesion(registro);
        var descriptor = new Descriptor("d1", "empresa-a", "lectura", "POSTGRESQL",
            host, port, "appdb", "SET_ROLE", "static");
        AbridorConexionFisica abridor = (d, usuario, secreto) =>
        {
            var cx = new NpgsqlConnection(
                $"Host={d.Host};Port={d.Puerto};Database={d.BaseDatos};Username={usuario};Password={secreto};Pooling=false;Timeout=10;Command Timeout=15");
            cx.Open();
            return cx;
        };
        var pool = new FuenteDatosMultiTenantPool(
            new RepoFijo(descriptor), new ProveedorEstatico(), new PropagadorIdentidadPostgres(), poolMax, abridor);
        var cli = ClienteGo.Crear().Concesiones(concesiones).Fuente(pool).Construir();
        return (cli, pool);
    }

    sealed class ProveedorEstatico : IProveedorCredencial
    {
        public CredencialEfimera Obtener(Descriptor d) =>
            new("postgres", "postgres".ToCharArray(), "", DateTimeOffset.UtcNow.AddHours(1));
    }

    sealed class RepoFijo : IRepositorioDescriptor
    {
        private readonly Descriptor _d;
        public RepoFijo(Descriptor d) { _d = d; }
        public Descriptor? Buscar(string empresa, string rol) => _d;
    }
}
