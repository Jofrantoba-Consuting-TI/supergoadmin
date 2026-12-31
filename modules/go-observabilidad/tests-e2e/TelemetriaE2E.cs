using System;
using System.Collections.Generic;
using System.Data.Common;
using System.Diagnostics;
using System.IO;
using System.Net.Http;
using System.Net.Security;
using System.Runtime.CompilerServices;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using DotNet.Testcontainers.Builders;
using DotNet.Testcontainers.Containers;
using Jofrantoba.Go.Adapters.Cupo;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Jofrantoba.Go.ControlPlane.Proceso;
using Jofrantoba.Go.Sdk;
using Microsoft.Extensions.Logging;
using Npgsql;
using OpenTelemetry.Exporter;
using OpenTelemetry.Logs;
using OpenTelemetry.Resources;
using Testcontainers.PostgreSql;
using Xunit;
using Xunit.Abstractions;

namespace Jofrantoba.Go.Observabilidad.E2E
{
    /// <summary>
    /// Recorrido completo: el SDK trabaja con PostgreSQL y su telemetria llega por OTLP con TLS 1.3 a un
    /// Collector real con la configuracion de <c>collector/collector.yaml</c>.
    /// </summary>
    public sealed class TelemetriaE2E : IAsyncLifetime
    {
        private const string Clave = "hunter2-NO-DEBE-APARECER";
        private const string Usuario = "ana@empresa-a";
        private static readonly byte[] K = Encoding.UTF8.GetBytes("clave-lab-de-32-bytes-xxxxxxxxxx");

        private readonly ITestOutputHelper _salida;
        private readonly PostgreSqlContainer _pg = new PostgreSqlBuilder().WithImage("postgres:16-alpine")
            .WithDatabase("appdb").WithUsername("postgres").WithPassword(Clave).Build();
        private readonly X509Certificate2 _cert;
        private readonly IContainer _collector;

        public TelemetriaE2E(ITestOutputHelper salida)
        {
            _salida = salida;
            using RSA rsa = RSA.Create(2048);
            var req = new CertificateRequest("CN=localhost", rsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
            var san = new SubjectAlternativeNameBuilder();
            san.AddDnsName("localhost");
            req.CertificateExtensions.Add(san.Build());
            _cert = req.CreateSelfSigned(DateTimeOffset.UtcNow.AddDays(-1), DateTimeOffset.UtcNow.AddDays(30));
            _collector = new ContainerBuilder().WithImage("otel/opentelemetry-collector-contrib:0.140.0")
                .WithPortBinding(4318, true)
                .WithResourceMapping(File.ReadAllBytes(Path.Combine(Aqui(), "../collector/collector.yaml")), "/etc/go/collector.yaml")
                .WithResourceMapping(Encoding.ASCII.GetBytes(_cert.ExportCertificatePem()), "/certs/server.crt")
                .WithResourceMapping(Encoding.ASCII.GetBytes(rsa.ExportPkcs8PrivateKeyPem()), "/certs/server.key")
                .WithCommand("--config=/etc/go/collector.yaml")
                .WithWaitStrategy(Wait.ForUnixContainer().UntilMessageIsLogged("Everything is ready"))
                .Build();
        }

        private static string Aqui([CallerFilePath] string ruta = "") => Path.GetDirectoryName(ruta)!;

        public Task InitializeAsync() => Task.WhenAll(_pg.StartAsync(), _collector.StartAsync());

        public async Task DisposeAsync()
        {
            await _collector.DisposeAsync();
            await _pg.DisposeAsync();
            _cert.Dispose();
        }

        /// <summary>El exportador comprueba el certificado del Collector contra la CA dada.</summary>
        private ILoggerFactory Registros(X509Certificate2 ca, SslProtocols tls = SslProtocols.Tls13)
        {
            int puerto = _collector.GetMappedPublicPort(4318);
            return LoggerFactory.Create(b => b.AddOpenTelemetry(o =>
            {
                o.IncludeFormattedMessage = true;
                o.SetResourceBuilder(ResourceBuilder.CreateEmpty().AddService("go-sdk"));
                o.AddOtlpExporter(e =>
                {
                    e.Protocol = OtlpExportProtocol.HttpProtobuf;
                    e.Endpoint = new Uri($"https://localhost:{puerto}/v1/logs");
                    e.TimeoutMilliseconds = 3000;
                    e.HttpClientFactory = () => new HttpClient(new SocketsHttpHandler
                    {
                        SslOptions = new SslClientAuthenticationOptions
                        {
                            EnabledSslProtocols = tls,
                            CertificateChainPolicy = new X509ChainPolicy
                            {
                                TrustMode = X509ChainTrustMode.CustomRootTrust,
                                CustomTrustStore = { ca },
                                RevocationMode = X509RevocationMode.NoCheck
                            }
                        }
                    });
                });
            }));
        }

        private sealed class Fijo : IProveedorCredencial, IRepositorioDescriptor
        {
            public Descriptor? Pg;
            public CredencialEfimera Obtener(Descriptor d) => new("postgres", Clave.ToCharArray(), "", DateTimeOffset.UtcNow.AddHours(1));
            public Descriptor? Buscar(string empresa, string rol) => null;
            public Descriptor? Buscar(string empresa, string fuente, string rol) => fuente == Pg!.Fuente ? Pg : null;
        }

        /// <summary>Deja abrir una sola conexion.</summary>
        private sealed class CupoDeUno : IFuenteDatosMultiTenant
        {
            private readonly IFuenteDatosMultiTenant _real;
            private int _pedidos;
            public CupoDeUno(IFuenteDatosMultiTenant real) { _real = real; }
            public DbConnection GetConnection(Concesion c) =>
                c.Fuente == "ventas" && Interlocked.Increment(ref _pedidos) > 1
                    ? throw new CupoAgotadoException(c.Empresa) : _real.GetConnection(c);
        }

        private (ClienteGo, FuenteDatosMultiTenantPool) Cablear(IPublicadorTelemetria telemetria, bool conCupo)
        {
            var bd = new Fijo
            {
                Pg = new Descriptor("d1", "empresa-a", "lectura", "POSTGRESQL", _pg.Hostname, _pg.GetMappedPublicPort(5432),
                    "appdb", "SET_ROLE", "static", "ventas")
            };
            var pool = new FuenteDatosMultiTenantPool(bd, new ProveedorCredencialConTelemetria(bd, telemetria),
                new PropagadorIdentidadConTelemetria(new PropagadorIdentidadMultimotor(), telemetria), 5, (d, u, s) =>
                {
                    var cx = new NpgsqlConnection($"Host={d.Host};Port={d.Puerto};Database={d.BaseDatos};Username={u};Password={s};Pooling=false");
                    cx.Open();
                    return cx;
                });
            var revocaciones = new ListaRevocacionEnMemoria();
            return (ClienteGo.Crear()
                .Concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K), revocaciones))
                .Fuente(conCupo ? new CupoDeUno(pool) : pool)
                .Revocador(new RevocarAcceso(revocaciones))
                .Telemetria(telemetria)
                .Construir(), pool);
        }

        private async Task<string> Recibido()
        {
            (string fuera, string error) = await _collector.GetLogsAsync();
            return fuera + error;
        }

        private static SesionGo Abrir(ClienteGo go, string fuente = "ventas") =>
            go.AbrirSesion("empresa-a", fuente, "lectura", Usuario, TimeSpan.FromMinutes(5));

        [Fact]
        public async Task Lo_que_hace_el_sdk_llega_al_collector_sin_secretos()
        {
            using (ILoggerFactory registros = Registros(_cert))
            {
                (ClienteGo go, FuenteDatosMultiTenantPool pool) = Cablear(new PublicadorTelemetriaOtel(registros.CreateLogger("go")), true);
                using (pool)
                {
                    string token;
                    using (SesionGo s = Abrir(go))
                    {
                        token = s.Token;
                        Assert.Throws<CupoAgotadoException>(() => Abrir(go));
                    }
                    Assert.Throws<KeyNotFoundException>(() => Abrir(go, "rrhh")); // sin definir
                    go.RevocarUsuario("empresa-a", Usuario);
                    Assert.Null(go.Resolver(token));
                }
                // Alguien se equivoca y registra un secreto por el mismo canal: lo frena el Collector.
                registros.CreateLogger("app").Log(LogLevel.Information, default,
                    new Dictionary<string, object?> { ["db.password"] = Clave, ["go.empresa"] = "empresa-a" }, null,
                    (_, _) => "conectando con password=" + Clave);
            } // al cerrar se envia lo pendiente

            string todo = await Recibido();
            foreach (string cuerpo in new[]
            {
                "go.resolver_concesion ok", "go.emitir_credencial ok", "go.propagar_identidad ok", "go.abrir_pool ok",
                "go.cupo denegado", "go.abrir_pool fail_closed", "go.revocar ok", "go.resolver_concesion denegado", "conectando con"
            })
            {
                Assert.Contains(cuerpo, todo);
            }
            Assert.Contains("go.rol: Str(ventas:lectura)", todo);
            Assert.Contains("go.motor: Str(POSTGRESQL)", todo);
            Assert.Contains("service.name: Str(go-sdk)", todo);
            Assert.DoesNotContain(Clave, todo);
            Assert.DoesNotContain("db.password", todo);
            Assert.DoesNotContain(Usuario, todo);
        }

        [Fact]
        public async Task El_collector_rechaza_tls_1_2_y_el_sdk_una_ca_ajena()
        {
            using RSA rsa = RSA.Create(2048);
            using X509Certificate2 ajena = new CertificateRequest("CN=localhost", rsa, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1)
                .CreateSelfSigned(DateTimeOffset.UtcNow.AddDays(-1), DateTimeOffset.UtcNow.AddDays(1));
            foreach ((X509Certificate2 ca, SslProtocols tls, string marca) in new[]
            {
                (_cert, SslProtocols.Tls12, "marca-tls12"), (ajena, SslProtocols.Tls13, "marca-ajena"), (_cert, SslProtocols.Tls13, "marca-buena")
            })
            {
                using ILoggerFactory r = Registros(ca, tls);
                new PublicadorTelemetriaOtel(r.CreateLogger("go")).Publicar(
                    new EventoTelemetria(marca, null, Operacion.Revocar, Resultado.Ok, null, 1));
            }
            string todo = await Recibido();
            Assert.Contains("marca-buena", todo);
            Assert.DoesNotContain("marca-tls12", todo);
            Assert.DoesNotContain("marca-ajena", todo);
        }

        [Fact]
        public async Task Con_el_collector_caido_las_sesiones_siguen_igual_de_rapido()
        {
            using ILoggerFactory registros = Registros(_cert);
            (ClienteGo go, FuenteDatosMultiTenantPool pool) = Cablear(new PublicadorTelemetriaOtel(registros.CreateLogger("go")), false);
            using (pool)
            {
                Abrir(go).Dispose();
                await _collector.StopAsync();
                double peor = 0;
                var total = Stopwatch.StartNew();
                int n = 0;
                for (; total.Elapsed < TimeSpan.FromSeconds(8); n++) // mas que el lote de 5 s y su espera
                {
                    var t = Stopwatch.StartNew();
                    Abrir(go).Dispose();
                    peor = Math.Max(peor, t.Elapsed.TotalMilliseconds);
                }
                _salida.WriteLine($"collector caido: {n} sesiones, peor {peor:F1} ms");
                Assert.True(n > 100, "sesiones: " + n);
                Assert.True(peor < 1000, $"peor apertura: {peor} ms");
            }
        }
    }
}
