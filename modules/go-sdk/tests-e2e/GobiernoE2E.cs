using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using DotNet.Testcontainers.Builders;
using DotNet.Testcontainers.Containers;
using Jofrantoba.Go.Adapters.Definicion;
using Jofrantoba.Go.Adapters.Gobierno;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Adapters.OpenBao;
using Jofrantoba.Go.Adapters.Rotacion;
using Jofrantoba.Go.Adapters.Transporte;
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
    /// <summary>
    /// P0-03 desde .NET contra el servicio real (el jar de go-gobierno, en otro proceso), administrado solo por su API.
    /// Antes: <c>mvn package</c> en go-gobierno/java. Paridad con GobiernoE2ETest de Java.
    /// </summary>
    public sealed class GobiernoE2E : IAsyncLifetime, IProveedorCredencial, IVerificadorIdentidad
    {
        private static readonly byte[] K = Encoding.UTF8.GetBytes("clave-lab-32-bytes-xxxxxxxxxxxxx");
        private static readonly TimeSpan Ttl = TimeSpan.FromMinutes(10);
        private static readonly string Modulos = Path.GetFullPath(Path.Combine(AppContext.BaseDirectory, "../../../../.."));
        private const string Rw = "read-write";
        private const string Pagos = "spiffe://prod.supergoadmin.io/tiendapay/pagos-api";

        private readonly PostgreSqlContainer _pg = new PostgreSqlBuilder().WithImage("postgres:16-alpine").Build();
        private readonly string _dir = Directory.CreateTempSubdirectory("go-gobierno-").FullName;
        private readonly RSA _claveIdp = RSA.Create(2048);
        private readonly List<IDisposable> _abiertos = new();
        private readonly ITestOutputHelper _salida;
        private HttpListener _idp = null!;
        private string _emisor = "";
        private X509Certificate2 _ca = null!;
        private Process? _servicio;
        private int _puertoApps;
        private HttpClient _api = null!;

        public GobiernoE2E(ITestOutputHelper salida) { _salida = salida; }

        // ---------- Laboratorio ----------

        public async Task InitializeAsync()
        {
            await _pg.StartAsync();
            Sql("postgres", "create role go_gobierno login password 'gobierno'; create role app login password 'app'");
            foreach (string bd in new[] { "gobierno", "copia", "operaciones", "reportes" }) { Sql("postgres", "create database " + bd); }
            foreach (string bd in new[] { "gobierno", "copia" })
            {
                foreach (string f in new[] { "go-adapters/sql/definiciones-pool.sql", "go-gobierno/sql/gobierno.sql", "go-gobierno/sql/permisos.sql" })
                {
                    Sql(bd, File.ReadAllText(Path.Combine(Modulos, f)));
                }
            }
            File.WriteAllText(Path.Combine(_dir, "bd"), "gobierno");
            var pedido = new CertificateRequest("CN=ca", ECDsa.Create(ECCurve.NamedCurves.nistP256), HashAlgorithmName.SHA256);
            pedido.CertificateExtensions.Add(new X509BasicConstraintsExtension(true, false, 0, true));
            _ca = pedido.CreateSelfSigned(DateTimeOffset.UtcNow.AddMinutes(-5), DateTimeOffset.UtcNow.AddDays(1));
            File.WriteAllText(Path.Combine(_dir, "ca.crt"), _ca.ExportCertificatePem());
            Emitir("servidor", s => { s.AddDnsName("localhost"); s.AddIpAddress(IPAddress.Loopback); });
            IniciarIdp();
            Servir();
        }

        public async Task DisposeAsync()
        {
            foreach (IDisposable d in Enumerable.Reverse(_abiertos)) { d.Dispose(); }
            Detener();
            _idp.Close();
            NpgsqlConnection.ClearAllPools();
            await _pg.DisposeAsync();
            Directory.Delete(_dir, true);
        }

        private string Cadena(string bd, string u = "postgres", string p = "postgres") =>
            $"Host=127.0.0.1;Port={_pg.GetMappedPublicPort(5432)};Database={bd};Username={u};Password={p};Pooling=false";

        private string Sql(string bd, string sql)
        {
            using var c = new NpgsqlConnection(Cadena(bd));
            c.Open();
            using var k = new NpgsqlCommand(sql, c);
            return k.ExecuteScalar()?.ToString() ?? "";
        }

        private MaterialMtls Emitir(string nombre, Action<SubjectAlternativeNameBuilder> san)
        {
            using var clave = ECDsa.Create(ECCurve.NamedCurves.nistP256);
            var r = new CertificateRequest("CN=" + nombre, clave, HashAlgorithmName.SHA256);
            var b = new SubjectAlternativeNameBuilder();
            san(b);
            r.CertificateExtensions.Add(b.Build());
            using X509Certificate2 c = r.Create(_ca, DateTimeOffset.UtcNow.AddMinutes(-1), DateTimeOffset.UtcNow.AddHours(1), RandomNumberGenerator.GetBytes(8));
            string crt = Path.Combine(_dir, nombre + ".crt"), key = Path.Combine(_dir, nombre + ".key");
            File.WriteAllText(key, clave.ExportPkcs8PrivateKeyPem());
            File.WriteAllText(crt, c.ExportCertificatePem());
            return new MaterialMtls(crt, key, Path.Combine(_dir, "ca.crt"));
        }

        private void IniciarIdp()
        {
            var libre = new System.Net.Sockets.TcpListener(IPAddress.Loopback, 0);
            libre.Start();
            _emisor = $"http://127.0.0.1:{((IPEndPoint)libre.LocalEndpoint).Port}/";
            libre.Stop();
            _idp = new HttpListener();
            _idp.Prefixes.Add(_emisor);
            _idp.Start();
            RSAParameters p = _claveIdp.ExportParameters(false);
            byte[] jwks = JsonSerializer.SerializeToUtf8Bytes(new { keys = new[] { new { kty = "RSA", kid = "k1", use = "sig", alg = "RS256", n = B64(p.Modulus!), e = B64(p.Exponent!) } } });
            _ = Task.Run(async () =>
            {
                while (_idp.IsListening)
                {
                    try
                    {
                        HttpListenerContext x = await _idp.GetContextAsync();
                        x.Response.ContentType = "application/json";
                        x.Response.Close(jwks, false);
                    }
                    catch (Exception e) when (e is HttpListenerException or ObjectDisposedException) { return; }
                }
            });
        }

        private static string B64(byte[] b) => Convert.ToBase64String(b).TrimEnd('=').Replace('+', '-').Replace('/', '_');

        private string Token(string usuario, string empresa, params string[] roles)
        {
            long ahora = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
            string t = B64(Encoding.UTF8.GetBytes("""{"alg":"RS256","typ":"JWT","kid":"k1"}""")) + "." + B64(JsonSerializer.SerializeToUtf8Bytes(new
            {
                iss = _emisor, aud = "go-gobierno", sub = usuario, tenant = empresa, realm_access = new { roles }, iat = ahora, exp = ahora + 300,
            }));
            return t + "." + B64(_claveIdp.SignData(Encoding.ASCII.GetBytes(t), HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1));
        }

        private Process Java(string bd, params string[] orden)
        {
            string jar = Path.Combine(Modulos, "go-gobierno/java/target/go-gobierno-0.1.0.jar");
            Assert.True(File.Exists(jar), "falta el servicio: ejecuta mvn package en go-gobierno/java");
            // Como Maven: se prefiere el JDK de JAVA_HOME; el java del PATH puede ser otra versión (el servicio exige Java 21).
            string? home = Environment.GetEnvironmentVariable("JAVA_HOME");
            string java = string.IsNullOrEmpty(home) ? "java" : Path.Combine(home, "bin", OperatingSystem.IsWindows() ? "java.exe" : "java");
            var i = new ProcessStartInfo(java) { RedirectStandardOutput = true, StandardOutputEncoding = Encoding.UTF8 };
            foreach (string a in new[] { "-Xmx128m", "-jar", jar }.Concat(orden)) { i.ArgumentList.Add(a); }
            foreach ((string n, string v) in new[]
            {
                ("BD", $"jdbc:postgresql://127.0.0.1:{_pg.GetMappedPublicPort(5432)}/{bd}"), ("BD_USUARIO", "go_gobierno"), ("BD_CLAVE_ARCHIVO", Path.Combine(_dir, "bd")),
                ("IDP_CLAVES", _emisor + "certs"), ("IDP_EMISOR", _emisor), ("IDP_AUDIENCIA", "go-gobierno"), ("LAB_IDP_SIN_TLS", "true"),
                ("CERTIFICADO", Path.Combine(_dir, "servidor.crt")), ("CLAVE", Path.Combine(_dir, "servidor.key")), ("CONFIANZA", Path.Combine(_dir, "ca.crt")),
                ("VIGENCIA_SEGUNDOS", "3"), ("PUERTO_APLICACIONES", _puertoApps.ToString()), ("PUERTO_PERSONAS", "0"),
            }) { i.Environment["GO_GOBIERNO_" + n] = v; }
            foreach ((string n, string v) in _entorno) { i.Environment["GO_GOBIERNO_" + n] = v; }
            return Process.Start(i)!;
        }

        private readonly Dictionary<string, string> _entorno = new();

        private void Servir()
        {
            _servicio = Java("gobierno", "servir");
            string? l;
            do { l = _servicio.StandardOutput.ReadLine(); } while (l != null && !l.StartsWith("LISTO", StringComparison.Ordinal));
            Assert.NotNull(l);
            int[] p = l!.Split(' ').Skip(1).Select(x => int.Parse(x.Split('=')[1])).ToArray();
            _puertoApps = p[0];
            var h = new SocketsHttpHandler();
            h.SslOptions.CertificateChainPolicy = new X509ChainPolicy { TrustMode = X509ChainTrustMode.CustomRootTrust, RevocationMode = X509RevocationMode.NoCheck };
            h.SslOptions.CertificateChainPolicy.CustomTrustStore.Add(_ca);
            string raiz = Path.Combine(_dir, "raiz.crt"); // tras pasar a los certificados de OpenBao
            if (File.Exists(raiz)) { h.SslOptions.CertificateChainPolicy.CustomTrustStore.Add(X509CertificateLoader.LoadCertificateFromFile(raiz)); }
            _api = new HttpClient(h) { BaseAddress = new Uri($"https://localhost:{p[1]}") };
        }

        private void Detener()
        {
            _servicio?.Kill(entireProcessTree: true); // el java del PATH de Windows es un lanzador: el servicio es su hijo
            _servicio?.WaitForExit();
        }

        private string Pedir(string metodo, string ruta, string token, string cuerpo = "", int espera = 200)
        {
            using var r = new HttpRequestMessage(new HttpMethod(metodo), ruta) { Content = new StringContent(cuerpo) };
            r.Headers.Authorization = new AuthenticationHeaderValue("Bearer", token);
            using HttpResponseMessage x = _api.Send(r);
            string t = new StreamReader(x.Content.ReadAsStream()).ReadToEnd();
            Assert.True((int)x.StatusCode == espera, $"{metodo} {ruta}: {(int)x.StatusCode} {t}");
            return t;
        }

        private string Ada => Token("ada", "*", "go-admin");
        private string Beto => Token("beto", "*", "go-aprobador");

        private void Importar(string yaml) => Pedir("POST", "/v1/import", Ada,
            yaml.Replace("host: db-prod", "host: 127.0.0.1").Replace("port: 5432", "port: " + _pg.GetMappedPublicPort(5432)));

        private void Decidir(string concesion, string decision) => Pedir("POST", $"/v1/grants/{concesion}/{decision}", Beto, """{"reason":"prueba"}""");

        private void Preparar()
        {
            Importar(File.ReadAllText(Path.Combine(Modulos, "go-gobierno/ejemplos/tiendapay.yaml")));
            Importar(File.ReadAllText(Path.Combine(Modulos, "go-gobierno/ejemplos/reportes.yaml")));
            Pedir("POST", "/v1/policies/operaciones/read-write/1/approve", Beto, """{"reason":"revisada"}""");
            Pedir("POST", "/v1/policies/reportes/read-only/1/approve", Beto, """{"reason":"revisada"}""");
            foreach (string g in new[] { "grant-001", "grant-002", "grant-003" }) { Decidir(g, "approve"); }
        }

        // ---------- La aplicacion ----------

        public CredencialEfimera Obtener(Descriptor d) => new("app", "app".ToCharArray(), "", DateTimeOffset.UtcNow.AddHours(1));

        public IdentidadVerificada Verificar(string t)
        {
            string[] p = t.Split('|');
            return new(p[0], p[1], p[2].Split(',').ToHashSet(), DateTimeOffset.UtcNow.AddSeconds(-1), DateTimeOffset.UtcNow.AddMinutes(10));
        }

        private const string Ana = "ana|norte|operaciones:read-write,reportes:read-only,reportes:read-write";

        private MaterialMtls Identidad(string componente) => Emitir(componente, s => s.AddUri(new Uri("spiffe://prod.supergoadmin.io/tiendapay/" + componente)));

        private ClienteGobiernoHttp Gobierno(MaterialMtls m) => new(new Uri($"https://localhost:{_puertoApps}"), m);

        /// <summary>Todas usan exactamente la misma configuracion; solo cambia su certificado.</summary>
        private ClienteGo Aplicacion(string componente, bool gobernada = true) =>
            Aplicacion(gobernada ? Identidad(componente) : null, this);

        private ClienteGo Aplicacion(MaterialMtls? identidad, IProveedorCredencial credenciales)
        {
            var definiciones = new RepositorioDefinicionPoolAdo(() => { var c = new NpgsqlConnection(Cadena("gobierno")); c.Open(); return c; });
            var fuente = new FuenteDatosMultiTenantPool(definiciones, credenciales, new PropagadorIdentidadPostgres(), 3,
                BordeBd.Abridor((_, cs) => new NpgsqlConnection(cs + ";Pooling=false"), ModoTransporte.Plano, null));
            ClienteGo.Builder b = ClienteGo.Crear().Fuente(fuente).Verificador(this)
                .Concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K), new ListaRevocacionEnMemoria()))
                .VigilarSesiones(TimeSpan.FromMilliseconds(200));
            ClienteGo go = (identidad != null ? b.Gobierno(Gobierno(identidad)) : b).Construir();
            _abiertos.Add(fuente);
            _abiertos.Add(go);
            return go;
        }

        private static string? Bd(SesionGo s)
        {
            using var k = s.Conexion.CreateCommand();
            k.CommandText = "select current_database()";
            return k.ExecuteScalar()?.ToString();
        }

        private static bool Sirve(SesionGo s) => Record.Exception(() => Bd(s)) == null;

        private void EsperarCorte(SesionGo s, string que)
        {
            var t = Stopwatch.StartNew();
            Assert.True(SpinWait.SpinUntil(() => !Sirve(s), TimeSpan.FromSeconds(8)), que);
            _salida.WriteLine($"[GO-GOBIERNO] {que}: cortada en {t.ElapsedMilliseconds} ms");
            Assert.False(s.Permite("PAGO_REGISTRAR"));
        }

        private static void Denegada(ClienteGo go, string servicio, string perfil) =>
            Assert.Throws<AccesoDenegadoException>(() => go.AbrirSesionConToken(Ana, servicio, perfil, Ttl));

        private static string Con(string kind, string spec) => $"apiVersion: governance.supergoadmin.io/v1alpha1\nkind: {kind}\nspec: {spec}";

        [Fact]
        public void Copiar_la_configuracion_de_otra_aplicacion_no_da_acceso()
        {
            Preparar();
            using (SesionGo s = Aplicacion("reportes-api", false).AbrirSesionConToken(Ana, "operaciones", Rw, Ttl))
            {
                _salida.WriteLine("[GO-GOBIERNO] antes: reportes-api abre " + Bd(s));
            }
            ClienteGo pagos = Aplicacion("pagos-api"), copia = Aplicacion("reportes-api"), lotes = Aplicacion("conciliacion");
            using (SesionGo s = pagos.AbrirSesionConToken(Ana, "operaciones", Rw, Ttl))
            {
                Assert.Equal("operaciones", Bd(s));
                Assert.True(s.Permite("PAGO_REGISTRAR"));
                Assert.False(s.Permite("PAGO_ANULAR"));
            }
            Denegada(copia, "operaciones", Rw);
            Denegada(copia, "reportes", Rw);
            Denegada(pagos, "reportes", "read-only");
            using (SesionGo s = copia.AbrirSesionConToken(Ana, "reportes", "read-only", Ttl)) { Assert.Equal("reportes-prod", s.Concesion.Fuente); }
            using (SesionGo s = lotes.AbrirSesionMaquina("norte", "operaciones", Rw, Ttl)) { Assert.Equal("workload:tiendapay/conciliacion", s.Concesion.UsuarioFinal); }
            Assert.Throws<AccesoDenegadoException>(() => pagos.AbrirSesionMaquina("norte", "operaciones", Rw, Ttl));

            // Otra CA con la misma identidad, y renovacion sin reiniciar.
            var ambito = new[] { new AmbitoAcceso("norte", "operaciones", Rw) };
            X509Certificate2 buena = _ca;
            var otra = new CertificateRequest("CN=ca", ECDsa.Create(ECCurve.NamedCurves.nistP256), HashAlgorithmName.SHA256);
            otra.CertificateExtensions.Add(new X509BasicConstraintsExtension(true, false, 0, true));
            _ca = otra.CreateSelfSigned(DateTimeOffset.UtcNow.AddMinutes(-5), DateTimeOffset.UtcNow.AddDays(1));
            MaterialMtls m = Emitir("rota", s => s.AddUri(new Uri(Pagos)));
            using ClienteGobiernoHttp g = Gobierno(m);
            Assert.Throws<InvalidOperationException>(() => g.Autorizar(ambito));
            _ca = buena;
            Thread.Sleep(1500);
            Emitir("rota", s => s.AddUri(new Uri(Pagos)));
            Assert.NotNull(g.Autorizar(ambito)[0]);
        }

        [Fact]
        public void Lo_que_se_retira_corta_solo_las_sesiones_que_corresponde()
        {
            Preparar();
            ClienteGo go = Aplicacion("pagos-api");
            using SesionGo otra = Aplicacion("reportes-api").AbrirSesionConToken(Ana, "reportes", "read-only", Ttl);
            foreach ((string que, Action quitar, Action volver) in new (string, Action, Action)[]
            {
                ("concesion suspendida", () => Decidir("grant-001", "suspend"), () => Decidir("grant-001", "reactivate")),
                ("componente apagado", () => Importar(Con("Workload", "{application: tiendapay, workload: pagos-api, active: false}")),
                    () => Importar(Con("Workload", "{application: tiendapay, workload: pagos-api}"))),
                ("servicio apagado", () => Importar(Con("DatabaseService", "{databaseService: operaciones, active: false}")),
                    () => Importar(Con("DatabaseService", "{databaseService: operaciones}"))),
                ("politica recortada", () =>
                {
                    Importar(Con("RolePolicy", "{databaseService: operaciones, accessProfile: read-write, operations: [PAGO_CONSULTAR, PAGO_ANULAR]}"));
                    Pedir("POST", "/v1/policies/operaciones/read-write/2/approve", Beto, """{"reason":"revisada"}""");
                }, () => { }),
            })
            {
                SesionGo s = go.AbrirSesionConToken(Ana, "operaciones", Rw, Ttl);
                quitar();
                EsperarCorte(s, que);
                Assert.True(Sirve(otra), que);
                volver();
            }
            using (SesionGo s = go.AbrirSesionConToken(Ana, "operaciones", Rw, Ttl))
            {
                Assert.True(s.Permite("PAGO_CONSULTAR"));
                Assert.False(s.Permite("PAGO_ANULAR")); // lo agregado no estaba en lo que se aprobo
            }

            // Plano de control caido: nada se extiende. Al volver, conserva todo.
            SesionGo t = go.AbrirSesionConToken(Ana, "operaciones", Rw, Ttl);
            Detener();
            Thread.Sleep(500);
            Assert.True(Sirve(t));
            EsperarCorte(t, "plano de control caido (vigencia 3 s)");
            Assert.Throws<InvalidOperationException>(() => go.AbrirSesionConToken(Ana, "operaciones", Rw, Ttl));
            Servir();
            using SesionGo u = go.AbrirSesionConToken(Ana, "operaciones", Rw, Ttl);
            Assert.True(Sirve(u));
        }

        /// <summary>
        /// Cadena completa con OpenBao real y el mismo openbao/pki.sh que se entrega: raiz, intermedia, certificado, go-gobierno,
        /// usuario de BD propio y sesion. Paridad con OpenBaoPkiE2ETest de Java, que ademas prueba el agente.
        /// </summary>
        [Fact]
        public async Task Con_OpenBao_cada_aplicacion_obtiene_solo_lo_suyo()
        {
            Preparar();
            await using IContainer bao = new ContainerBuilder().WithImage("openbao/openbao:2.2.0").WithEnvironment("BAO_DEV_ROOT_TOKEN_ID", "root")
                .WithCommand("server", "-dev", "-dev-tls", "-dev-listen-address=0.0.0.0:8200").WithPortBinding(8200, true)
                .WithExtraHost("host.docker.internal", "host-gateway")
                .WithResourceMapping(File.ReadAllBytes(Path.Combine(Modulos, "go-gobierno/openbao/pki.sh")), "/pki.sh")
                .WithWaitStrategy(Wait.ForUnixContainer().UntilMessageIsLogged("Development mode should NOT be used")).Build();
            await bao.StartAsync();
            async Task<string> Sh(string orden)
            {
                ExecResult r = await bao.ExecAsync(new[] { "sh", "-c",
                    "export BAO_ADDR=https://127.0.0.1:8200 BAO_TOKEN=root BAO_CACERT=$(find /tmp -name '*-ca.pem' | head -1); " + orden });
                Assert.True(r.ExitCode == 0, orden + "\n" + r.Stdout + r.Stderr);
                return r.Stdout;
            }
            string f = Path.Combine(_dir, "openbao-ca.pem");
            File.WriteAllText(f, await Sh("cat $BAO_CACERT"));
            await Sh("bao secrets enable database");
            await Sh("bao write database/config/pg plugin_name=postgresql-database-plugin allowed_roles='*' username=postgres password=postgres"
                + $" connection_url='postgresql://{{{{username}}}}:{{{{password}}}}@host.docker.internal:{_pg.GetMappedPublicPort(5432)}/postgres?sslmode=disable'");
            foreach (string rol in new[] { "norte-operaciones-rw", "norte-reportes-ro" })
            {
                await Sh($"bao write database/roles/{rol} db_name=pg default_ttl=10m max_ttl=10m creation_statements="
                    + "\"CREATE ROLE \\\"{{name}}\\\" LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}' CONNECTION LIMIT 1\"");
            }
            await Sh("sh /pki.sh laboratorio prod && sh /pki.sh gobierno prod localhost norte-operaciones-rw norte-reportes-ro");
            await Sh("sh /pki.sh componente prod tiendapay pagos-api norte-operaciones-rw");
            await Sh("sh /pki.sh componente prod tiendapay reportes-api norte-reportes-ro");

            async Task Emitir(string archivo, string rol, string datos)
            {
                using JsonDocument d = JsonDocument.Parse(await Sh($"bao write -format=json pki_prod/issue/{rol} private_key_format=pkcs8 {datos}"));
                JsonElement x = d.RootElement.GetProperty("data");
                File.WriteAllText(Path.Combine(_dir, archivo + ".key"), x.GetProperty("private_key").GetString() + "\n");
                File.WriteAllText(Path.Combine(_dir, archivo + ".crt"), x.GetProperty("certificate").GetString() + "\n" + x.GetProperty("issuing_ca").GetString() + "\n");
            }
            // go-gobierno pasa de la CA anterior a la de OpenBao sin reiniciarse.
            await Emitir("servidor", "go-gobierno", "common_name=localhost uri_sans=spiffe://prod.supergoadmin.io/go/gobierno");
            File.WriteAllText(Path.Combine(_dir, "ca.crt"), await Sh("bao read -field=certificate pki_prod/cert/ca"));
            File.WriteAllText(Path.Combine(_dir, "raiz.crt"), await Sh("bao read -field=certificate pki_raiz/cert/ca"));
            foreach (string c in new[] { "pagos-api", "reportes-api" })
            {
                await Emitir(c, "prod.tiendapay." + c, $"common_name=prod.tiendapay.{c} exclude_cn_from_sans=true uri_sans=spiffe://prod.supergoadmin.io/tiendapay/{c}");
            }
            Thread.Sleep(2000);

            MaterialMtls Material(string c, string confianza) => new(Path.Combine(_dir, c + ".crt"), Path.Combine(_dir, c + ".key"), Path.Combine(_dir, confianza));
            SesionOpenBao Entrar(string c, string rol) => new(new[] { new Uri("https://localhost:1"), new Uri($"https://localhost:{bao.GetMappedPublicPort(8200)}") }, Material(c, "openbao-ca.pem"),
                "prod.tiendapay." + rol, TimeSpan.FromSeconds(5));
            static Descriptor De(string rol) => new("d", "norte", "x", "POSTGRESQL", "127.0.0.1", 1, "x", "SET_ROLE", "database/creds/" + rol);

            SesionOpenBao sesion = Entrar("pagos-api", "pagos-api");
            var credenciales = new ProveedorCredencialOpenBao(sesion);
            using (SesionGo s = Aplicacion(Material("pagos-api", "raiz.crt"), credenciales).AbrirSesionConToken(Ana, "operaciones", Rw, Ttl))
            {
                using var k = s.Conexion.CreateCommand();
                k.CommandText = "select current_user || ' ' || current_database() || ' ' || current_setting('go.usuario_final')";
                string u = k.ExecuteScalar()!.ToString()!;
                _salida.WriteLine("[GO-PKI] sesion de pagos-api: " + u);
                Assert.StartsWith("v-cert", u);
                Assert.EndsWith(" operaciones ana", u);
            }

            // Aunque evite a GO, reportes-api no llega a la base de pagos.
            var e = Assert.Throws<ProveedorCredencialOpenBao.CredencialOpenBaoException>(() =>
                new ProveedorCredencialOpenBao(Entrar("reportes-api", "pagos-api")).Obtener(De("norte-operaciones-rw")));
            _salida.WriteLine("[GO-PKI] reportes-api entra como pagos-api: " + e.Message);
            var suyo = new ProveedorCredencialOpenBao(Entrar("reportes-api", "reportes-api"));
            Assert.NotEmpty(suyo.Obtener(De("norte-reportes-ro")).Usuario);
            e = Assert.Throws<ProveedorCredencialOpenBao.CredencialOpenBaoException>(() => suyo.Obtener(De("norte-operaciones-rw")));
            _salida.WriteLine("[GO-PKI] reportes-api pide la credencial de pagos-api: " + e.Message);
            ClienteGo reportes = Aplicacion(Material("reportes-api", "raiz.crt"), suyo);
            Denegada(reportes, "operaciones", Rw);
            reportes.AbrirSesionConToken(Ana, "reportes", "read-only", Ttl).Dispose();

            // Rotacion, token anulado por un administrador y baja.
            bool Existe(CredencialEfimera c) => Sql("postgres", $"select count(*) from pg_roles where rolname = '{c.Usuario}'") == "1";
            CredencialEfimera a = credenciales.Obtener(De("norte-operaciones-rw"));
            Assert.True(Existe(a));
            new RevocadorCredencialOpenBao(sesion).Revocar(a.LeaseId);
            Assert.False(Existe(a));
            Thread.Sleep(5100);
            await Sh("for i in $(bao list -format=json auth/token/accessors | tr -d '[]\", '); do bao token lookup -format=json -accessor $i 2>/dev/null"
                + " | grep -q tiendapay.pagos-api && bao token revoke -accessor $i; done; true");
            CredencialEfimera b = credenciales.Obtener(De("norte-operaciones-rw"));
            Assert.True(Existe(b));
            await Sh("sh /pki.sh baja prod tiendapay pagos-api");
            Assert.True(SpinWait.SpinUntil(() => !Existe(b), TimeSpan.FromSeconds(10)));
            Assert.Throws<ProveedorCredencialOpenBao.CredencialOpenBaoException>(() => credenciales.Obtener(De("norte-operaciones-rw")));

            // Sin permisos en OpenBao: la credencial la entrega go-gobierno, y la retira aunque no se use el SDK.
            Detener();
            _entorno["OPENBAO"] = $"https://localhost:{bao.GetMappedPublicPort(8200)}";
            _entorno["OPENBAO_CONFIANZA"] = f;
            _entorno["OPENBAO_ROL"] = "prod.go.gobierno";
            Servir();
            var gobierno = Gobierno(Material("pagos-api", "raiz.crt"));
            var entregadas = gobierno.Credenciales();
            using (SesionGo s = Aplicacion(Material("pagos-api", "raiz.crt"), entregadas).AbrirSesionConToken(Ana, "operaciones", Rw, Ttl))
            {
                Assert.Equal("operaciones", Bd(s));
            }
            Descriptor d = new("d", "norte", Rw, "POSTGRESQL", "127.0.0.1", 1, "x", "SET_ROLE", "x", "operaciones");
            Assert.Throws<ClienteGobiernoHttp.CredencialNegadaException>(() => Gobierno(Material("reportes-api", "raiz.crt")).Credenciales().Obtener(d));
            CredencialEfimera devuelta = entregadas.Obtener(d), suelta = entregadas.Obtener(d);
            entregadas.Revocar(devuelta.LeaseId);
            Assert.False(Existe(devuelta));
            Assert.True(Existe(suelta));
            Decidir("grant-001", "suspend");
            var t = Stopwatch.StartNew();
            Assert.True(SpinWait.SpinUntil(() => !Existe(suelta), TimeSpan.FromSeconds(10)));
            _salida.WriteLine($"[GO-ENTREGA] concesion suspendida: usuario de BD borrado en {t.ElapsedMilliseconds} ms");
            Assert.Throws<ClienteGobiernoHttp.CredencialNegadaException>(() => entregadas.Obtener(d));
        }

        [Fact]
        public void La_exportacion_se_restaura_identica_en_otra_base()
        {
            Preparar();
            string yaml = Pedir("GET", "/v1/export", Ada);
            Pedir("GET", "/v1/export", Token("dora", "norte", "go-solicitante"), espera: 403);
            string f = Path.Combine(_dir, "todo.yaml");
            File.WriteAllText(f, yaml);
            using (Process p = Java("copia", "restaurar", f)) { p.StandardOutput.ReadToEnd(); p.WaitForExit(); Assert.Equal(0, p.ExitCode); }
            using (Process p = Java("copia", "exportar")) { Assert.Equal(yaml, p.StandardOutput.ReadToEnd()); p.WaitForExit(); }
            Assert.Equal("3", Sql("copia", "select count(*) from go_governance.service_grant where state = 'active'"));
        }
    }
}
