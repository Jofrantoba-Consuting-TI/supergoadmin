using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Data.Common;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net.Http;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using DotNet.Testcontainers.Builders;
using DotNet.Testcontainers.Containers;
using DotNet.Testcontainers.Networks;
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

// Certificacion multiproceso del cupo con relevo (P0-01/02). Criterio fijado de antemano:
//   Montaje: 2 pools Java y 2 pools .NET, cada uno en su propio proceso del sistema operativo, contra un mismo
//            Valkey y un mismo PostgreSQL, compartiendo el cupo de la empresa "cert". Cada pool llega a la BD y a
//            Valkey por su propio proxy de Toxiproxy, asi que se lo puede aislar solo a el.
//   Fallas:  particion de Valkey (la BD sigue alcanzable), particion completa (BD y Valkey) y kill -9 de un pool.
//   Medida:  cada 25 ms se cuentan las conexiones abiertas de verdad en pg_stat_activity, filtradas por la marca
//            de sesion (application_name = Fuentes.MarcaSesion) de los cuatro pools.
//   Pasa si: ninguna muestra supera el cupo efectivo; cada zombi (aislado o muerto) queda relevado; tras el relevo
//            el zombi no abre ninguna sesion nueva (no vuelve a contar); y una instancia nueva del pool muerto opera.
// Solo corre con GO_CERT_MULTIPROCESO=1. Imprime una linea "RESULTADO PASS" o "RESULTADO FAIL".

internal static class Multiproceso
{
    const string Empresa = "cert";
    const int Limite = 8;          // cupo efectivo: la suma de los cuatro pools nunca debe superarlo
    const int Hilos = 6;           // por pool
    const int TamanoPool = 6;      // por pool: 4 x 6 = 24 > 8, siempre hay contencion
    const int VigenciaMs = 3000;   // lo que tarda un permiso sin renovar en quedar incierto
    const string ClaveBd = "cert";
    static readonly TimeSpan EsperaRelevo = TimeSpan.FromSeconds(40);
    static readonly HttpClient Http = new();

    /// <summary>Un pool del montaje: su lenguaje, su rol (por el que se distingue) y su usuario de BD propio.</summary>
    sealed record Pool(string Nombre, bool Java, string Rol, string Usuario, int PuertoPg, int PuertoValkey)
    {
        public string ProxyPg => "pg_" + Nombre;
        public string ProxyValkey => "vk_" + Nombre;
        public string Marca => Fuentes.MarcaSesion(Empresa, null, Rol);
    }

    /// <summary>Un proceso en marcha: lee su salida y guarda lo ultimo que informo.</summary>
    sealed class Proceso
    {
        public readonly Pool Pool;
        public readonly Process P;
        public long Atendidas;
        public long Errores;
        public volatile string Ultimo = "";
        public readonly TaskCompletionSource Listo = new(TaskCreationOptions.RunContinuationsAsynchronously);

        public Proceso(Pool pool, Process p, string bitacora)
        {
            Pool = pool;
            P = p;
            // Compartida: la instancia nueva de un pool escribe en la misma bitacora que la que se mato, y en Windows el
            // escritor de la anterior sigue abierto.
            var log = new StreamWriter(new FileStream(bitacora, FileMode.Append, FileAccess.Write, FileShare.ReadWrite))
            {
                AutoFlush = true
            };
            p.OutputDataReceived += (_, e) =>
            {
                if (e.Data == null) return;
                if (e.Data.StartsWith("LISTO ", StringComparison.Ordinal)) Listo.TrySetResult();
                else if (e.Data.StartsWith("ESTADO ", StringComparison.Ordinal))
                {
                    foreach (string campo in e.Data.Split(' '))
                    {
                        if (campo.StartsWith("atendidas=", StringComparison.Ordinal)) Interlocked.Exchange(ref Atendidas, long.Parse(campo[10..]));
                        else if (campo.StartsWith("errores=", StringComparison.Ordinal)) Interlocked.Exchange(ref Errores, long.Parse(campo[8..]));
                    }
                    int i = e.Data.IndexOf(" ultimo=", StringComparison.Ordinal);
                    Ultimo = i < 0 ? "" : e.Data[(i + 8)..];
                }
                lock (log) log.WriteLine(e.Data);
            };
            p.ErrorDataReceived += (_, e) => { if (e.Data != null) lock (log) log.WriteLine(e.Data); };
            p.BeginOutputReadLine();
            p.BeginErrorReadLine();
        }

        public long LeerAtendidas() => Interlocked.Read(ref Atendidas);

        /// <summary>kill -9: el sistema operativo termina el proceso sin que cierre nada.</summary>
        public void Matar()
        {
            try { P.Kill(entireProcessTree: true); } catch (InvalidOperationException) { /* ya termino */ }
            P.WaitForExit(10_000);
        }
    }

    /// <summary>Lo que se va viendo: maximo en la BD, relevos y si algun zombi volvio a abrir sesiones.</summary>
    sealed class Vigia
    {
        public int Maximo;
        public long Muestras;
        public readonly ConcurrentDictionary<string, string> UsuarioDe = new();         // participante -> usuario de BD
        public readonly ConcurrentDictionary<string, DateTime> Relevados = new();       // usuario de BD -> cuando
        public readonly ConcurrentDictionary<string, HashSet<int>> PidsAlRelevar = new(); // usuario -> sesiones que tenia
        public readonly ConcurrentDictionary<string, bool> Vigilados = new();           // usuario -> ¿se vigila como zombi?
        public readonly ConcurrentQueue<string> Violaciones = new();
    }

    public static async Task<bool?> Ejecutar()
    {
        if (Environment.GetEnvironmentVariable("GO_CERT_MULTIPROCESO") != "1")
        {
            Console.WriteLine("── multiproceso: omitido (activar con GO_CERT_MULTIPROCESO=1)");
            return null;
        }
        string jar = BuscarJar();
        string java = Path.Combine(Environment.GetEnvironmentVariable("JAVA_HOME") ?? "", "bin",
            OperatingSystem.IsWindows() ? "java.exe" : "java");
        if (!File.Exists(java)) java = "java";
        string bitacoras = Path.Combine(Path.GetTempPath(), "go-cert-multiproceso-" + DateTime.Now.ToString("yyyyMMdd-HHmmss"));
        Directory.CreateDirectory(bitacoras);
        Console.WriteLine($"── Escenario: multiproceso (2 Java + 2 .NET, Toxiproxy, kill -9) · bitacoras en {bitacoras}");

        await using INetwork net = new NetworkBuilder().Build();
        await net.CreateAsync();
        await using PostgreSqlContainer pg = new PostgreSqlBuilder().WithImage("postgres:16-alpine")
            .WithDatabase("postgres").WithUsername("postgres").WithPassword("postgres")
            .WithNetwork(net).WithNetworkAliases("pgdb").Build();
        await using IContainer valkey = new ContainerBuilder().WithImage("valkey/valkey:8.1-alpine")
            .WithNetwork(net).WithNetworkAliases("valkey").WithPortBinding(6379, true)
            .WithWaitStrategy(Wait.ForUnixContainer().UntilPortIsAvailable(6379)).Build();
        var toxiBuilder = new ContainerBuilder().WithImage("ghcr.io/shopify/toxiproxy:2.9.0").WithNetwork(net)
            .WithCommand("-host=0.0.0.0").WithPortBinding(8474, true)
            .WithWaitStrategy(Wait.ForUnixContainer().UntilHttpRequestIsSucceeded(r => r.ForPort(8474).ForPath("/version")));
        for (int i = 1; i <= 8; i++) toxiBuilder = toxiBuilder.WithPortBinding(8600 + i, true);
        await using IContainer toxi = toxiBuilder.Build();
        await Task.WhenAll(pg.StartAsync(), valkey.StartAsync(), toxi.StartAsync());

        string api = $"http://{toxi.Hostname}:{toxi.GetMappedPublicPort(8474)}";
        var pools = new List<Pool>();
        string[] nombres = { "j1", "j2", "n1", "n2" };
        for (int i = 0; i < 4; i++)
        {
            int pPg = 8601 + 2 * i, pVk = 8602 + 2 * i;
            var p = new Pool(nombres[i], i < 2, "rol_" + nombres[i], "cert_" + nombres[i],
                toxi.GetMappedPublicPort(pPg), toxi.GetMappedPublicPort(pVk));
            pools.Add(p);
            await Api(HttpMethod.Post, api + "/proxies", $"{{\"name\":\"{p.ProxyPg}\",\"listen\":\"0.0.0.0:{pPg}\",\"upstream\":\"pgdb:5432\",\"enabled\":true}}");
            await Api(HttpMethod.Post, api + "/proxies", $"{{\"name\":\"{p.ProxyValkey}\",\"listen\":\"0.0.0.0:{pVk}\",\"upstream\":\"valkey:6379\",\"enabled\":true}}");
        }
        string adminCs = new NpgsqlConnectionStringBuilder(pg.GetConnectionString()) { Pooling = false }.ConnectionString;
        NpgsqlConnection Admin() { var c = new NpgsqlConnection(adminCs); c.Open(); return c; }
        using (NpgsqlConnection a = Admin())
        {
            foreach (Pool p in pools) Sql(a, $"CREATE ROLE {p.Usuario} LOGIN PASSWORD '{ClaveBd}'");
        }

        // El plano de control: su propio control de cupos (el mismo Valkey, sin proxy) y el conciliador que releva.
        using ConnectionMultiplexer mux = await ConnectionMultiplexer.ConnectAsync($"{valkey.Hostname}:{valkey.GetMappedPublicPort(6379)}");
        IDatabase db = mux.GetDatabase();
        ControlCuposValkey control = new ControlCuposValkey(db, Limite, "go:", TimeSpan.FromMilliseconds(VigenciaMs)).ReteniendoInciertos();
        control.DeclararLibroNuevo();
        var repo = new RepoPorRol(pools.ToDictionary(p => p.Rol, p => Descriptor(p, toxi.Hostname)));
        using IDisposable conciliador = new ConciliadorCupos(control, repo, new TerminadorSesionesAdoNet(_ => Admin()))
            .Programar(TimeSpan.FromSeconds(1));

        var vigia = new Vigia();
        using var fin = new CancellationTokenSource();
        Task muestreo = Task.Run(() => Muestrear(Admin, db, pools, vigia, fin.Token));

        var procesos = new Dictionary<string, Proceso>();
        var actas = new List<(string fase, bool pasa, string detalle)>();
        Proceso Lanzar(Pool p)
        {
            var psi = p.Java
                ? new ProcessStartInfo(java) { ArgumentList = { "-Xmx256m", "-jar", jar } }
                : new ProcessStartInfo(Environment.ProcessPath!);
            if (!p.Java)
            {
                if (Path.GetFileNameWithoutExtension(Environment.ProcessPath!) == "dotnet") // "dotnet GoSdkCert.dll"
                {
                    psi.ArgumentList.Add(typeof(Multiproceso).Assembly.Location);
                }
                psi.ArgumentList.Add("trabajador-cupo");
            }
            foreach (string x in new[] { p.Nombre, toxi.Hostname, "" + p.PuertoPg, toxi.Hostname, "" + p.PuertoValkey, p.Rol,
                p.Usuario, ClaveBd, "" + Limite, "" + VigenciaMs, "" + Hilos, "" + TamanoPool })
            {
                psi.ArgumentList.Add(x);
            }
            psi.RedirectStandardOutput = psi.RedirectStandardError = true;
            psi.UseShellExecute = false;
            var pr = new Proceso(p, Process.Start(psi)!, Path.Combine(bitacoras, p.Nombre + ".log"));
            procesos[p.Nombre] = pr;
            return pr;
        }

        bool pasa = false;
        try
        {
            foreach (Pool p in pools) Lanzar(p);
            Task todos = Task.WhenAll(procesos.Values.Select(x => x.Listo.Task));
            if (await Task.WhenAny(todos, Task.Delay(TimeSpan.FromSeconds(60))) != todos)
            {
                throw new InvalidOperationException("no arrancaron todos los pools; ver bitacoras en " + bitacoras);
            }

            // F0: todos atienden.
            await Task.Delay(TimeSpan.FromSeconds(10));
            bool atienden = procesos.Values.All(x => x.LeerAtendidas() > 0);
            actas.Add(("arranque", atienden, string.Join(" · ", procesos.Values.Select(x => $"{x.Pool.Nombre} {x.LeerAtendidas()} atendidas"))));
            // Sin el participante en sus anotaciones, el conciliador no puede relevar a ese pool (version anterior).
            string[] sinParticipante = pools.Where(p => !vigia.UsuarioDe.Values.Contains(p.Usuario)).Select(p => p.Nombre).ToArray();
            actas.Add(("anotan el participante", sinParticipante.Length == 0, sinParticipante.Length == 0 ? "los cuatro pools"
                : "no lo anotan: " + string.Join(",", sinParticipante) + " (¿falta mvn install de go-adapters antes del jar?)"));

            // F1: j1 pierde Valkey; la BD le sigue llegando. Sus lugares siguen ocupados mientras sus sesiones existan.
            Pool j1 = pools[0];
            vigia.Vigilados[j1.Usuario] = true;
            await Proxy(api, j1.ProxyValkey, false);
            long otrosAntes = Otros(procesos, j1);
            await Task.Delay(TimeSpan.FromMilliseconds(VigenciaMs * 3));
            await Proxy(api, j1.ProxyValkey, true);
            await Task.Delay(TimeSpan.FromSeconds(6));
            actas.Add(("particion-valkey j1", Otros(procesos, j1) > otrosAntes,
                $"los demas atendieron {Otros(procesos, j1) - otrosAntes} · j1 {(vigia.Relevados.ContainsKey(j1.Usuario) ? "relevado" : "no relevado")}"));

            // F2: n1 queda aislado de la BD y de Valkey: Toxiproxy corta sus sesiones. Debe quedar relevado y, al
            //     volver la red, no abrir nada.
            Pool n1 = pools[2];
            vigia.Vigilados[n1.Usuario] = true;
            await Proxy(api, n1.ProxyPg, false);
            await Proxy(api, n1.ProxyValkey, false);
            bool n1Relevado = await EsperarRelevo(vigia, n1);
            await Task.Delay(TimeSpan.FromSeconds(3));
            await Proxy(api, n1.ProxyPg, true);
            await Proxy(api, n1.ProxyValkey, true);
            await Task.Delay(TimeSpan.FromSeconds(8));
            actas.Add(("particion-total n1", n1Relevado, n1Relevado ? "relevado; al volver la red no abrio sesiones nuevas si no hay violaciones" : "no quedo relevado a tiempo"));

            // F3: kill -9 de j2. Debe quedar relevado; despues una instancia nueva del mismo pool vuelve a operar.
            Pool j2 = pools[1];
            vigia.Vigilados[j2.Usuario] = true;
            procesos[j2.Nombre].Matar();
            bool j2Relevado = await EsperarRelevo(vigia, j2);
            vigia.Vigilados[j2.Usuario] = false; // desde aqui sus sesiones son de la instancia nueva
            Proceso j2b = Lanzar(j2);
            await j2b.Listo.Task.WaitAsync(TimeSpan.FromSeconds(60));
            await Task.Delay(TimeSpan.FromSeconds(10));
            actas.Add(("kill-9 j2 + instancia nueva", j2Relevado && j2b.LeerAtendidas() > 0,
                $"{(j2Relevado ? "relevado" : "no relevado")} · la instancia nueva atendio {j2b.LeerAtendidas()}"));

            // F4: kill -9 de n2, sin reemplazo. Debe quedar relevado; los demas siguen.
            Pool n2 = pools[3];
            vigia.Vigilados[n2.Usuario] = true;
            long otros4 = Otros(procesos, n2);
            procesos[n2.Nombre].Matar();
            bool n2Relevado = await EsperarRelevo(vigia, n2);
            await Task.Delay(TimeSpan.FromSeconds(6));
            actas.Add(("kill-9 n2", n2Relevado && Otros(procesos, n2) > otros4,
                $"{(n2Relevado ? "relevado" : "no relevado")} · los demas atendieron {Otros(procesos, n2) - otros4}"));
        }
        finally
        {
            fin.Cancel();
            try { await muestreo; } catch (OperationCanceledException) { /* fin */ }
            foreach (Proceso x in procesos.Values) x.Matar();
        }

        bool dentroDelCupo = vigia.Maximo <= Limite;
        actas.Add(("cupo", dentroDelCupo, $"maximo {vigia.Maximo} conexiones abiertas en {vigia.Muestras} muestras, cupo {Limite}"));
        actas.Add(("zombis", vigia.Violaciones.IsEmpty,
            vigia.Violaciones.IsEmpty ? "ningun zombi relevado abrio sesiones nuevas" : string.Join(" · ", vigia.Violaciones.Take(5))));
        Console.WriteLine("\n  fase                          veredicto  detalle");
        foreach (var (fase, ok, detalle) in actas) Console.WriteLine($"  {fase,-29} {(ok ? "PASA" : "FALLA"),-10} {detalle}");
        foreach (Proceso x in procesos.Values)
            Console.WriteLine($"  [{x.Pool.Nombre}] atendidas {x.LeerAtendidas()} · errores {Interlocked.Read(ref x.Errores)} · ultimo: {x.Ultimo}");
        pasa = actas.All(a => a.pasa);
        Console.WriteLine($"RESULTADO {(pasa ? "PASS" : "FAIL")} multiproceso · maximo {vigia.Maximo}/{Limite} · relevados {string.Join(",", vigia.Relevados.Keys.OrderBy(k => k))}");
        return pasa;
    }

    static long Otros(Dictionary<string, Proceso> procesos, Pool fuera) =>
        procesos.Values.Where(x => x.Pool.Nombre != fuera.Nombre).Sum(x => x.LeerAtendidas());

    static async Task<bool> EsperarRelevo(Vigia v, Pool p)
    {
        var hasta = DateTime.UtcNow + EsperaRelevo;
        while (DateTime.UtcNow < hasta)
        {
            if (v.Relevados.ContainsKey(p.Usuario)) return true;
            await Task.Delay(100);
        }
        return false;
    }

    /// <summary>
    /// Cada 25 ms: cuantas conexiones hay de verdad en la BD (por marca de sesion) y de quien. Cada 100 ms, ademas,
    /// quien fue relevado segun Valkey. Tras el relevo, una sesion nueva del zombi es una violacion.
    /// </summary>
    static async Task Muestrear(Func<NpgsqlConnection> admin, IDatabase db, List<Pool> pools, Vigia v, CancellationToken fin)
    {
        string[] marcas = pools.Select(p => p.Marca).ToArray();
        string sesiones = "go:" + Empresa + ":cupo:sesiones", relevos = "go:" + Empresa + ":cupo:gen";
        using NpgsqlConnection a = admin();
        var reloj = Stopwatch.StartNew();
        long proximaValkey = 0;
        while (!fin.IsCancellationRequested)
        {
            var porUsuario = new Dictionary<string, HashSet<int>>();
            using (var k = new NpgsqlCommand("SELECT usename, pid FROM pg_stat_activity WHERE application_name = ANY (@m)", a))
            {
                k.Parameters.AddWithValue("m", marcas);
                using var rd = await k.ExecuteReaderAsync(fin);
                while (await rd.ReadAsync(fin))
                {
                    string u = rd.IsDBNull(0) ? "?" : rd.GetString(0);
                    (porUsuario.TryGetValue(u, out var s) ? s : porUsuario[u] = new HashSet<int>()).Add(rd.GetInt32(1));
                }
            }
            int total = porUsuario.Values.Sum(s => s.Count);
            if (total > v.Maximo) v.Maximo = total;
            v.Muestras++;
            foreach (var (usuario, pids) in porUsuario)
            {
                if (v.Vigilados.TryGetValue(usuario, out bool vigilado) && vigilado
                    && v.PidsAlRelevar.TryGetValue(usuario, out var tenia))
                {
                    foreach (int pid in pids.Where(x => !tenia.Contains(x)))
                    {
                        v.Violaciones.Enqueue($"{usuario} abrio la sesion {pid} tras ser relevado");
                        tenia.Add(pid); // una vez por sesion
                    }
                }
            }
            if (reloj.ElapsedMilliseconds >= proximaValkey)
            {
                proximaValkey = reloj.ElapsedMilliseconds + 100;
                foreach (HashEntry h in await db.HashGetAllAsync(sesiones))
                {
                    string[] campos = ((string)h.Value!).Split('\u001f');
                    if (campos.Length > 6 && campos[6].Length > 0) v.UsuarioDe[campos[6]] = campos[1];
                }
                foreach (HashEntry h in await db.HashGetAllAsync(relevos))
                {
                    if (v.UsuarioDe.TryGetValue(h.Name!, out string? usuario) && !v.Relevados.ContainsKey(usuario))
                    {
                        v.Relevados[usuario] = DateTime.UtcNow;
                        v.PidsAlRelevar[usuario] = porUsuario.TryGetValue(usuario, out var s) ? new HashSet<int>(s) : new HashSet<int>();
                        Console.WriteLine($"  · relevado el participante {h.Name} ({usuario}); tenia {v.PidsAlRelevar[usuario].Count} sesiones");
                    }
                }
            }
            try { await Task.Delay(25, fin); } catch (OperationCanceledException) { return; }
        }
    }

    /// <summary>El pool .NET del montaje: mismo comportamiento y misma salida que TrabajadorCupo de Java.</summary>
    public static int Trabajador(string[] a)
    {
        if (a.Length != 12)
        {
            Console.Error.WriteLine("uso: trabajador-cupo nombre hostPg puertoPg hostValkey puertoValkey rol usuario clave limite vigenciaMs hilos pool");
            return 2;
        }
        string nombre = a[0], rol = a[5], usuario = a[6], clave = a[7];
        int hilos = int.Parse(a[10]);
        // Tiempos cortos: con la red cortada, fallar rapido en vez de colgarse.
        var opciones = ConfigurationOptions.Parse($"{a[3]}:{a[4]}");
        opciones.AbortOnConnectFail = false;
        opciones.ConnectTimeout = 1000;
        opciones.SyncTimeout = 1000;
        ConnectionMultiplexer mux = ConnectionMultiplexer.Connect(opciones);
        ControlCuposValkey control = new ControlCuposValkey(mux.GetDatabase(), long.Parse(a[8]), "go:",
            TimeSpan.FromMilliseconds(long.Parse(a[9]))).ReteniendoInciertos();
        var descriptor = new Descriptor("d", Empresa, rol, "POSTGRESQL", a[1], int.Parse(a[2]), "postgres", "SET_ROLE", "x");
        var fuente = new FuenteDatosMultiTenantPool(new RepoPorRol(new Dictionary<string, Descriptor> { [rol] = descriptor }),
            new Fija(usuario, clave), new PropagadorIdentidadPostgres(), int.Parse(a[11]),
            BordeBd.Abridor((_, cs) => new NpgsqlConnection(cs + ";Timeout=3"), ModoTransporte.Plano, null), null,
            new OpcionesCupo(control, TimeSpan.FromSeconds(2)));
        long atendidas = 0, errores = 0;
        string ultimo = "";
        for (int i = 0; i < hilos; i++)
        {
            new Thread(() =>
            {
                while (true)
                {
                    try
                    {
                        using DbConnection c = fuente.GetConnection(new Concesion("c", Empresa, rol, "ana@cert",
                            DateTimeOffset.UtcNow, DateTimeOffset.UtcNow.AddHours(1)));
                        using DbCommand k = c.CreateCommand();
                        k.CommandText = "select pg_sleep(0.05)";
                        k.ExecuteNonQuery();
                        Interlocked.Increment(ref atendidas);
                    }
                    catch (Exception e)
                    {
                        Interlocked.Increment(ref errores);
                        Volatile.Write(ref ultimo, e.Message.Replace('\n', ' '));
                        Thread.Sleep(50);
                    }
                }
            }) { IsBackground = true, Name = "carga-" + i }.Start();
        }
        Console.WriteLine("LISTO " + nombre);
        while (true)
        {
            Thread.Sleep(1000);
            Console.WriteLine($"ESTADO {nombre} atendidas={Interlocked.Read(ref atendidas)} errores={Interlocked.Read(ref errores)} ultimo={Volatile.Read(ref ultimo)}");
        }
    }

    static Descriptor Descriptor(Pool p, string host) =>
        new("d", Empresa, p.Rol, "POSTGRESQL", host, p.PuertoPg, "postgres", "SET_ROLE", "x");

    /// <summary>El descriptor de cada pool es el de su proxy: asi lo anota en Valkey y asi lo reconoce el conciliador.</summary>
    sealed class RepoPorRol : IRepositorioDescriptor
    {
        private readonly Dictionary<string, Descriptor> _porRol;
        public RepoPorRol(Dictionary<string, Descriptor> porRol) { _porRol = porRol; }
        public Descriptor? Buscar(string empresa, string rol) => _porRol.GetValueOrDefault(rol);
    }

    sealed class Fija : IProveedorCredencial
    {
        private readonly string _usuario, _clave;
        public Fija(string usuario, string clave) { _usuario = usuario; _clave = clave; }
        public CredencialEfimera Obtener(Descriptor d) => new(_usuario, _clave.ToCharArray(), "", DateTimeOffset.UtcNow.AddHours(1));
    }

    static async Task Proxy(string api, string nombre, bool habilitado) =>
        await Api(HttpMethod.Post, $"{api}/proxies/{nombre}", $"{{\"enabled\":{(habilitado ? "true" : "false")}}}");

    static async Task Api(HttpMethod m, string url, string? body)
    {
        using var req = new HttpRequestMessage(m, url);
        if (body != null) req.Content = new StringContent(body, Encoding.UTF8, "application/json");
        using HttpResponseMessage resp = await Http.SendAsync(req);
        resp.EnsureSuccessStatusCode();
    }

    static void Sql(NpgsqlConnection a, string q)
    {
        using var k = new NpgsqlCommand(q, a);
        k.ExecuteNonQuery();
    }

    /// <summary>El jar del pool Java: GO_CERT_JAR, o el que deja "mvn package" en modules/go-sdk/cert/java.</summary>
    static string BuscarJar()
    {
        if (Environment.GetEnvironmentVariable("GO_CERT_JAR") is string j && File.Exists(j)) return j;
        for (var d = new DirectoryInfo(AppContext.BaseDirectory); d != null; d = d.Parent)
        {
            string c = Path.Combine(d.FullName, "java", "target", "go-cert-trabajador.jar");
            if (File.Exists(c)) return c;
        }
        throw new FileNotFoundException(
            "falta el pool Java: mvn -f modules/go-sdk/cert/java/pom.xml package (o GO_CERT_JAR=<ruta del jar>)");
    }
}
