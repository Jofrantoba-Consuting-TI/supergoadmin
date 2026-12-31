using System;
using System.Data.Common;
using System.IO;
using System.Net.Http;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using System.Threading.Tasks;
using DotNet.Testcontainers.Builders;
using DotNet.Testcontainers.Containers;
using DotNet.Testcontainers.Networks;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Adapters.Transporte;
using Jofrantoba.Go.Adapters.Valkey;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Microsoft.Data.SqlClient;
using MySqlConnector;
using Npgsql;
using StackExchange.Redis;
using Xunit;

namespace Jofrantoba.Go.Adapters.E2E
{
    /// <summary>Certificados autofirmados de laboratorio, en un directorio temporal que se borra al terminar.</summary>
    internal sealed class CertificadosLab : IDisposable
    {
        public readonly string Dir = Directory.CreateTempSubdirectory("go-tls-").FullName;
        public readonly byte[] Crt;
        public readonly byte[] Key;

        public CertificadosLab()
        {
            using RSA rsa = RSA.Create(2048);
            Crt = Encoding.ASCII.GetBytes(Emitir(rsa));
            Key = Encoding.ASCII.GetBytes(rsa.ExportPkcs8PrivateKeyPem() + "\n");
            File.WriteAllBytes(Ca, Crt);
            using RSA otra = RSA.Create(2048);
            File.WriteAllText(CaIncorrecta, Emitir(otra));
        }

        public string Ca => Path.Combine(Dir, "ca.pem");
        public string CaIncorrecta => Path.Combine(Dir, "ca-incorrecta.pem");

        public static X509Certificate2Collection Leer(string pem)
        {
            var c = new X509Certificate2Collection();
            c.ImportFromPemFile(pem);
            return c;
        }

        private static string Emitir(RSA rsa)
        {
            var req = new CertificateRequest("CN=localhost,O=GO-LAB", rsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
            var san = new SubjectAlternativeNameBuilder();
            san.AddDnsName("localhost");
            san.AddIpAddress(System.Net.IPAddress.Loopback);
            req.CertificateExtensions.Add(san.Build());
            req.CertificateExtensions.Add(new X509EnhancedKeyUsageExtension(new OidCollection { new("1.3.6.1.5.5.7.3.1") }, false));
            using X509Certificate2 c = req.CreateSelfSigned(DateTimeOffset.UtcNow.AddDays(-1), DateTimeOffset.UtcNow.AddDays(30));
            return c.ExportCertificatePem() + "\n";
        }

        public void Dispose() => Directory.Delete(Dir, true);
    }

    internal static class LabTls
    {
        /// <summary>El certificado cubre localhost; se fija para no depender de lo que informe Docker.</summary>
        public const string Host = "localhost";

        public const string ArranquePg =
            "cp /certs-src/server.* /var/lib/postgresql/; chown postgres:postgres /var/lib/postgresql/server.*; "
          + "chmod 600 /var/lib/postgresql/server.key; exec docker-entrypoint.sh postgres -c ssl=on "
          + "-c ssl_min_protocol_version=TLSv1.3 -c ssl_cert_file=/var/lib/postgresql/server.crt "
          + "-c ssl_key_file=/var/lib/postgresql/server.key";

        public static ContainerBuilder Base(CertificadosLab c, string imagen, int puerto) => new ContainerBuilder()
            .WithImage(imagen)
            .WithPortBinding(puerto, true)
            .WithResourceMapping(c.Crt, "/certs-src/server.crt")
            .WithResourceMapping(c.Key, "/certs-src/server.key");

        public static ContainerBuilder Postgres(CertificadosLab c) => Base(c, "postgres:16-alpine", 5432)
            .WithEnvironment("POSTGRES_PASSWORD", "postgres").WithEnvironment("POSTGRES_DB", "appdb")
            .WithEntrypoint("sh", "-ec", ArranquePg);

        public static DbConnection Crear(string motor, string cadena) => motor switch
        {
            "POSTGRESQL" => new NpgsqlConnection(cadena),
            "MYSQL" => new MySqlConnection(cadena),
            "SQLSERVER" => new SqlConnection(cadena),
            _ => throw new ArgumentException(motor)
        };

        /// <summary>Espera a que el servidor acepte sesiones reales (el log se adelanta).</summary>
        public static async Task Esperar(Action abrir)
        {
            for (int i = 0; ; i++)
            {
                try { abrir(); return; }
                catch (Exception) when (i < 120) { await Task.Delay(1000); }
            }
        }

        public static string? Escalar(DbConnection cx, string sql, int columna = 0)
        {
            using DbCommand cmd = cx.CreateCommand();
            cmd.CommandText = sql; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo de la prueba
            using DbDataReader r = cmd.ExecuteReader();
            return r.Read() && !r.IsDBNull(columna) ? r.GetValue(columna).ToString() : null;
        }

        public static Concesion Concesion() => Llaves.Concesion("ana@empresa-a", TimeSpan.FromMinutes(15));

        public sealed class Repo : IRepositorioDescriptor
        {
            private readonly Descriptor _d;
            public Repo(Descriptor d) { _d = d; }
            public Descriptor? Buscar(string empresa, string rol) => _d;
        }
    }

    /// <summary>
    /// Canal de BD con y sin TLS en los tres motores por el camino productivo (pool + BordeBd): el
    /// propio servidor confirma si va cifrado, y con una CA ajena no se conecta. Paridad con
    /// TransporteBdMotoresTest.
    /// </summary>
    public sealed class TransporteBdE2E : IAsyncLifetime
    {
        private const string SaPass = "Str0ng!Passw0rd";
        private readonly CertificadosLab _certs = new();
        private IContainer? _c;

        public Task InitializeAsync() => Task.CompletedTask;

        public async Task DisposeAsync()
        {
            if (_c != null) await _c.DisposeAsync();
            _certs.Dispose();
        }

        [Fact]
        public Task Postgresql() => Comprobar("POSTGRESQL", 5432, "appdb", "postgres", "postgres",
            LabTls.Postgres(_certs), new PropagadorIdentidadPostgres(), MaterialTlsBd.Postgres,
            cx => LabTls.Escalar(cx, "select case when ssl then version end from pg_stat_ssl where pid = pg_backend_pid()"));

        [Fact]
        public Task Mysql() => Comprobar("MYSQL", 3306, "appdb", "root", "root",
            LabTls.Base(_certs, "mysql:8.0", 3306)
                .WithEnvironment("MYSQL_ROOT_PASSWORD", "root").WithEnvironment("MYSQL_ROOT_HOST", "%")
                .WithEnvironment("MYSQL_DATABASE", "appdb")
                .WithEntrypoint("sh", "-ec",
                    "mkdir -p /etc/mysql/certs; cp /certs-src/server.* /etc/mysql/certs/; chown -R mysql:mysql /etc/mysql/certs; "
                  + "chmod 600 /etc/mysql/certs/server.key; exec docker-entrypoint.sh mysqld "
                  + "--default-authentication-plugin=mysql_native_password --tls-version=TLSv1.3 "
                  + "--ssl-ca=/etc/mysql/certs/server.crt --ssl-cert=/etc/mysql/certs/server.crt --ssl-key=/etc/mysql/certs/server.key"),
            new PropagadorIdentidadMysql(), MaterialTlsBd.MySql,
            cx => LabTls.Escalar(cx, "SHOW SESSION STATUS LIKE 'Ssl_version'", 1) is { Length: > 0 } v ? v : null);

        [Fact]
        public Task Sqlserver() => Comprobar("SQLSERVER", 1433, "master", "sa", SaPass,
            LabTls.Base(_certs, "mcr.microsoft.com/mssql/server:2025-latest", 1433)
                .WithEnvironment("ACCEPT_EULA", "Y").WithEnvironment("MSSQL_SA_PASSWORD", SaPass)
                .WithCreateParameterModifier(p => p.User = "root")
                .WithEntrypoint("sh", "-ec",
                    "mkdir -p /var/opt/mssql/certs; cp /certs-src/server.* /var/opt/mssql/certs/; "
                  + "printf '[network]\\ntlscert = /var/opt/mssql/certs/server.crt\\ntlskey = /var/opt/mssql/certs/server.key\\nforceencryption = 0\\n' > /var/opt/mssql/mssql.conf; "
                  + "chown -R mssql:mssql /var/opt/mssql; chmod 600 /var/opt/mssql/certs/server.key; "
                  + "exec /usr/sbin/runuser -u mssql -- /opt/mssql/bin/sqlservr"),
            new PropagadorIdentidadSqlServer(), pem => MaterialTlsBd.SqlServer("localhost", pem),
            cx => LabTls.Escalar(cx, "SELECT encrypt_option FROM sys.dm_exec_connections WHERE session_id = @@SPID") == "TRUE" ? "TRUE" : null);

        private async Task Comprobar(string motor, int puerto, string bd, string usuario, string clave,
            ContainerBuilder contenedor, IPropagadorIdentidad propagador, Func<string, MaterialTlsBd> material,
            Func<DbConnection, string?> cifrado)
        {
            _c = contenedor.Build();
            await _c.StartAsync();
            var d = new Descriptor("d", "empresa-a", "lectura", motor, LabTls.Host, _c.GetMappedPublicPort(puerto), bd, "X", "lab");

            FuenteDatosMultiTenantPool Fuente(ModoTransporte modo, MaterialTlsBd? m) => new(
                new LabTls.Repo(d), new Fija(usuario, clave), propagador, 2, BordeBd.Abridor(LabTls.Crear, modo, m));

            await LabTls.Esperar(() => BordeBd.Abridor(LabTls.Crear, ModoTransporte.Plano, null)(d, usuario, clave).Dispose());

            using (var claro = Fuente(ModoTransporte.Plano, null))
            using (DbConnection cx = claro.GetConnection(LabTls.Concesion()))
            {
                Assert.Null(cifrado(cx));
                Assert.Equal("1", LabTls.Escalar(cx, "SELECT 1"));
            }
            using (var tls = Fuente(ModoTransporte.Tls, material(_certs.Ca)))
            using (DbConnection cx = tls.GetConnection(LabTls.Concesion()))
            {
                string? version = cifrado(cx);
                Assert.Equal(motor == "SQLSERVER" ? "TRUE" : "TLSv1.3", version);
                Assert.Equal("1", LabTls.Escalar(cx, "SELECT 1"));
            }
            using var ajena = Fuente(ModoTransporte.Tls, material(_certs.CaIncorrecta));
            Assert.ThrowsAny<DbException>(() => ajena.GetConnection(LabTls.Concesion())); // fail-closed
        }

        private sealed class Fija : IProveedorCredencial
        {
            private readonly string _u, _c;
            public Fija(string u, string c) { _u = u; _c = c; }
            public CredencialEfimera Obtener(Descriptor d) =>
                new(_u, _c.ToCharArray(), "lease-lab", DateTimeOffset.UtcNow.AddHours(1));
        }
    }

    /// <summary>
    /// Flujo rector (Valkey, OpenBao, PostgreSQL) con cada canal en TLS o en claro de forma
    /// independiente, por los bordes de produccion. Paridad con TransporteCombinacionesTest.
    /// </summary>
    public sealed class TransporteCombinacionesE2E : IClassFixture<TransporteCombinacionesE2E.Infra>
    {
        private readonly Infra _i;
        public TransporteCombinacionesE2E(Infra i) { _i = i; }

        public static TheoryData<ModoTransporte, ModoTransporte, ModoTransporte> Combinaciones()
        {
            const ModoTransporte P = ModoTransporte.Plano, T = ModoTransporte.Tls;
            return new() { { P, P, P }, { T, T, T }, { P, T, T }, { T, P, T }, { P, T, P }, { T, T, P }, { P, P, T }, { T, P, P } };
        }

        [Theory]
        [MemberData(nameof(Combinaciones))]
        public void El_flujo_funciona_en_cualquier_combinacion(ModoTransporte bd, ModoTransporte valkey, ModoTransporte bao)
        {
            var pol = new PoliticaTransporte(bd, valkey, bao);
            using ConnectionMultiplexer mux = _i.Valkey(pol.Valkey, _i.CaLab);
            var registro = new RegistroConcesionValkey(mux.GetDatabase(), Llaves.KIndex, Llaves.KSeal, "go:concesion:");
            registro.Guardar(LabTls.Concesion(), "tok-combo", TimeSpan.FromMinutes(2));
            Concesion? resuelta = registro.Resolver("tok-combo");
            Assert.NotNull(resuelta);

            using var fuente = new FuenteDatosMultiTenantPool(new LabTls.Repo(_i.Descriptor), _i.OpenBao(pol.OpenBao, _i.CaBao),
                new PropagadorIdentidadPostgres(), 2, BordeBd.Abridor(LabTls.Crear, pol.Bd,
                    pol.Bd == ModoTransporte.Tls ? MaterialTlsBd.Postgres(_i.Certs.Ca) : null));
            using DbConnection cx = fuente.GetConnection(resuelta);
            Assert.Equal(pol.Bd == ModoTransporte.Tls ? "TLSv1.3" : null, LabTls.Escalar(cx,
                "select case when ssl then version end from pg_stat_ssl where pid = pg_backend_pid()"));
            Assert.StartsWith("v-", LabTls.Escalar(cx, "select current_user")); // usuario dinamico, no el administrador
            Assert.Equal("ana@empresa-a", LabTls.Escalar(cx, "select current_setting('go.usuario_final')"));
            Assert.Equal("1", LabTls.Escalar(cx, "select count(*) from t_demo"));
        }

        [Fact]
        public void Con_una_ca_ajena_no_se_conecta()
        {
            X509Certificate2Collection ajena = CertificadosLab.Leer(_i.Certs.CaIncorrecta);
            Assert.Throws<RedisConnectionException>(() => _i.Valkey(ModoTransporte.Tls, ajena));
            Assert.Throws<Jofrantoba.Go.Adapters.OpenBao.ProveedorCredencialOpenBao.CredencialOpenBaoException>(
                () => _i.OpenBao(ModoTransporte.Tls, ajena).Obtener(_i.Descriptor));
        }

        [Fact]
        public void Un_nombre_que_no_figura_en_el_certificado_se_rechaza()
        {
            // 127.0.0.2 llega al mismo servidor en Windows y Linux, pero no esta en el certificado.
            Assert.Throws<RedisConnectionException>(() =>
                BordeValkey.Crear("127.0.0.2", _i.PuertoValkey(ModoTransporte.Tls), ModoTransporte.Tls, _i.CaLab));
        }

        public sealed class Infra : IAsyncLifetime
        {
            private const string Token = "root";
            internal readonly CertificadosLab Certs = new();
            private readonly INetwork _red = new NetworkBuilder().Build();
            private IContainer _pg = default!, _valkey = default!, _bao = default!, _baoTls = default!;
            internal X509Certificate2Collection CaLab = default!, CaBao = default!;
            internal Descriptor Descriptor = default!;

            internal int PuertoValkey(ModoTransporte m) => _valkey.GetMappedPublicPort(m == ModoTransporte.Tls ? 6380 : 6379);

            internal ConnectionMultiplexer Valkey(ModoTransporte m, X509Certificate2Collection ca) =>
                BordeValkey.Crear(LabTls.Host, PuertoValkey(m), m, m == ModoTransporte.Tls ? ca : null);

            internal Jofrantoba.Go.Adapters.OpenBao.ProveedorCredencialOpenBao OpenBao(ModoTransporte m, X509Certificate2Collection ca) =>
                BordeOpenBao.Crear(LabTls.Host, Bao(m).GetMappedPublicPort(8200), Token, m,
                    m == ModoTransporte.Tls ? ca : null, TimeSpan.FromSeconds(10));

            private IContainer Bao(ModoTransporte m) => m == ModoTransporte.Tls ? _baoTls : _bao;

            public async Task InitializeAsync()
            {
                CaLab = CertificadosLab.Leer(Certs.Ca);
                await _red.CreateAsync();
                _pg = LabTls.Postgres(Certs).WithNetwork(_red).WithNetworkAliases("pg-lab").Build();
                _valkey = LabTls.Base(Certs, "valkey/valkey:8.1-alpine", 6379).WithPortBinding(6380, true)
                    .WithCommand("valkey-server", "--port", "6379", "--tls-port", "6380",
                        "--tls-cert-file", "/certs-src/server.crt", "--tls-key-file", "/certs-src/server.key",
                        "--tls-ca-cert-file", "/certs-src/server.crt", "--tls-auth-clients", "no", "--tls-protocols", "TLSv1.3")
                    .WithWaitStrategy(Wait.ForUnixContainer().UntilMessageIsLogged("Ready to accept connections"))
                    .Build();
                _bao = ConstruirBao("-dev");
                _baoTls = ConstruirBao("-dev", "-dev-tls");
                await Task.WhenAll(_pg.StartAsync(), _valkey.StartAsync(), _bao.StartAsync(), _baoTls.StartAsync());

                Descriptor = new Descriptor("d", "empresa-a", "lectura", "POSTGRESQL", LabTls.Host,
                    _pg.GetMappedPublicPort(5432), "appdb", "SET_ROLE", "openbao:database/creds/rol-empresa-a");
                await LabTls.Esperar(() =>
                {
                    using DbConnection cx = BordeBd.Abridor(LabTls.Crear, ModoTransporte.Plano, null)(Descriptor, "postgres", "postgres");
                    using DbCommand cmd = cx.CreateCommand();
                    cmd.CommandText = "CREATE ROLE rol_app_lectura NOLOGIN; CREATE TABLE t_demo (id INT PRIMARY KEY); "
                        + "INSERT INTO t_demo VALUES (1); GRANT SELECT ON t_demo TO rol_app_lectura;";
                    cmd.ExecuteNonQuery();
                });

                string logs = "";
                await LabTls.Esperar(() =>
                {
                    (string so, string se) = _baoTls.GetLogsAsync().GetAwaiter().GetResult();
                    logs = so + se;
                    Assert.Contains("BAO_CACERT='", logs);
                });
                byte[] ca = await _baoTls.ReadFileAsync(Regex.Match(logs, "BAO_CACERT='([^']+)'").Groups[1].Value);
                string rutaCa = Path.Combine(Certs.Dir, "bao-ca.pem");
                await File.WriteAllBytesAsync(rutaCa, ca);
                CaBao = CertificadosLab.Leer(rutaCa);

                await Configurar(ModoTransporte.Plano);
                await Configurar(ModoTransporte.Tls);
            }

            private IContainer ConstruirBao(params string[] modo) => new ContainerBuilder()
                .WithImage("openbao/openbao:2.2.0").WithNetwork(_red)
                .WithEnvironment("BAO_DEV_ROOT_TOKEN_ID", Token)
                .WithCommand("server").WithCommand(modo).WithCommand("-dev-listen-address=0.0.0.0:8200")
                .WithPortBinding(8200, true)
                .WithWaitStrategy(Wait.ForUnixContainer().UntilMessageIsLogged("Development mode should NOT"))
                .Build();

            private async Task Configurar(ModoTransporte m)
            {
                using HttpClient http = BordeOpenBao.ClienteHttp(m, m == ModoTransporte.Tls ? CaBao : null, TimeSpan.FromSeconds(10));
                string url = (m == ModoTransporte.Tls ? "https" : "http") + $"://{LabTls.Host}:{Bao(m).GetMappedPublicPort(8200)}/v1/";
                async Task Post(string ruta, object cuerpo)
                {
                    using var req = new HttpRequestMessage(HttpMethod.Post, url + ruta);
                    req.Headers.Add("X-Vault-Token", Token);
                    req.Content = new StringContent(JsonSerializer.Serialize(cuerpo), Encoding.UTF8, "application/json");
                    using HttpResponseMessage r = await http.SendAsync(req);
                    r.EnsureSuccessStatusCode();
                }
                await Post("sys/mounts/database", new { type = "database" });
                await Post("database/config/pg-lab", new
                {
                    plugin_name = "postgresql-database-plugin",
                    allowed_roles = "rol-empresa-a",
                    connection_url = "postgresql://{{username}}:{{password}}@pg-lab:5432/appdb?sslmode=disable",
                    username = "postgres",
                    password = "postgres"
                });
                await Post("database/roles/rol-empresa-a", new
                {
                    db_name = "pg-lab",
                    creation_statements = "CREATE ROLE \"{{name}}\" WITH LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}'; "
                        + "GRANT rol_app_lectura TO \"{{name}}\";",
                    default_ttl = "15m",
                    max_ttl = "1h"
                });
            }

            public async Task DisposeAsync()
            {
                foreach (IContainer c in new[] { _baoTls, _bao, _valkey, _pg })
                {
                    if (c != null) await c.DisposeAsync();
                }
                await _red.DisposeAsync();
                Certs.Dispose();
            }
        }
    }
}
