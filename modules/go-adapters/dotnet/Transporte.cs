using System;
using System.Data.Common;
using System.IO;
using System.Net.Http;
using System.Net.Security;
using System.Security.Authentication;
using System.Security.Cryptography.X509Certificates;
using System.Threading;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Adapters.OpenBao;
using Jofrantoba.Go.Contracts.Dto;
using StackExchange.Redis;

namespace Jofrantoba.Go.Adapters.Transporte
{
    /// <summary>
    /// Modo de transporte de un canal (BD, Valkey, OpenBao). Vive en el borde, no en el
    /// <see cref="Descriptor"/>. Paridad con Java.
    /// </summary>
    public enum ModoTransporte
    {
        /// <summary>Canal en claro: opt-out <b>explicito</b> para infraestructura que aun no tiene TLS.</summary>
        Plano,

        /// <summary>Canal cifrado con cadena verificada (GO-19).</summary>
        Tls
    }

    /// <summary>
    /// Transporte de cada canal, <b>independiente</b> de los demas. <b>Nacemos seguros</b>:
    /// <see cref="Segura"/> pone los tres en TLS y apagarlo es siempre un acto explicito.
    /// </summary>
    public sealed record PoliticaTransporte(ModoTransporte Bd, ModoTransporte Valkey, ModoTransporte OpenBao)
    {
        public static PoliticaTransporte Segura() => new(ModoTransporte.Tls, ModoTransporte.Tls, ModoTransporte.Tls);

        public static PoliticaTransporte EnClaro() =>
            new(ModoTransporte.Plano, ModoTransporte.Plano, ModoTransporte.Plano);

        public PoliticaTransporte ConBd(ModoTransporte modo) => this with { Bd = modo };
        public PoliticaTransporte ConValkey(ModoTransporte modo) => this with { Valkey = modo };
        public PoliticaTransporte ConOpenBao(ModoTransporte modo) => this with { OpenBao = modo };

        public PoliticaTransporte SinTlsBd() => ConBd(ModoTransporte.Plano);
        public PoliticaTransporte SinTlsValkey() => ConValkey(ModoTransporte.Plano);
        public PoliticaTransporte SinTlsOpenBao() => ConOpenBao(ModoTransporte.Plano);
    }

    /// <summary>
    /// Material TLS que aporta ops para el canal de BD. Los drivers .NET no leen truststores PKCS12
    /// como los de Java: PostgreSQL y MySQL toman la CA en PEM; SQL Server valida contra el almacen de
    /// confianza del sistema o contra el certificado exacto del servidor.
    /// </summary>
    public sealed record MaterialTlsBd
    {
        private MaterialTlsBd() { }

        /// <summary>Ruta al PEM de la CA raiz (PostgreSQL, MySQL).</summary>
        public string? CaPem { get; private init; }

        /// <summary>Nombre que debe figurar en el certificado del servidor (SQL Server).</summary>
        public string? HostNameInCertificate { get; private init; }

        /// <summary>Certificado exacto del servidor (SQL Server); null = cadena contra el sistema.</summary>
        public string? CertificadoServidor { get; private init; }

        public static MaterialTlsBd Postgres(string caPem) => new() { CaPem = Exigir(caPem, "CA PEM de PostgreSQL") };

        public static MaterialTlsBd MySql(string caPem) => new() { CaPem = Exigir(caPem, "CA PEM de MySQL") };

        /// <param name="certificadoServidor">
        /// si se indica, el driver exige <b>ese</b> certificado; si no, valida la cadena contra las CA
        /// del sistema operativo, donde ops debe haber instalado la suya
        /// </param>
        public static MaterialTlsBd SqlServer(string hostNameInCertificate, string? certificadoServidor = null) =>
            new()
            {
                HostNameInCertificate = Exigir(hostNameInCertificate, "hostNameInCertificate de SQL Server"),
                CertificadoServidor = certificadoServidor
            };

        /// <summary>
        /// Oracle por TCPS: la confianza (wallet) la aporta ops en la configuracion del driver (ADR-014),
        /// no la cadena de conexion.
        /// </summary>
        public static MaterialTlsBd Oracle() => new();

        private static string Exigir(string? v, string que) =>
            string.IsNullOrWhiteSpace(v) ? throw new ArgumentException("falta " + que) : v;
    }

    /// <summary>
    /// Transporte de una base concreta: con varias fuentes, una puede exigir TLS y otra no tenerlo todavia.
    /// <c>Material</c> es obligatorio en TLS.
    /// </summary>
    public sealed record TransporteBd(ModoTransporte Modo, MaterialTlsBd? Material);

    /// <summary>
    /// Borde del canal de BD: arma la cadena ADO.NET por motor con el TLS encendido o <b>apagado de
    /// forma explicita</b>, sin dejarlo al criterio del driver. Lleva <c>Pooling=false</c>: el pool es
    /// el de GO. La version TLS 1.3 la impone el servidor, igual que en Java.
    /// </summary>
    public static class BordeBd
    {
        private static readonly PrimeraASolas AperturaOracle = new(TimeSpan.FromSeconds(5));

        /// <summary>
        /// Abridor para <see cref="FuenteDatosMultiTenantPool"/> con el transporte aplicado.
        /// <paramref name="crear"/> recibe (motor, cadena) y devuelve la conexion del driver sin abrir;
        /// este modulo no depende de ningun driver.
        /// </summary>
        public static AbridorConexionFisica Abridor(Func<string, string, DbConnection> crear,
            ModoTransporte modo, MaterialTlsBd? material)
        {
            if (modo == ModoTransporte.Tls && material == null)
            {
                throw SinMaterial("la BD");
            }
            return Abridor(crear, _ => new TransporteBd(modo, material));
        }

        /// <summary>
        /// Para aplicaciones con varias bases: el transporte se elige <b>por cada una</b>, y
        /// <paramref name="crear"/> elige el driver segun el motor.
        /// </summary>
        public static AbridorConexionFisica Abridor(Func<string, string, DbConnection> crear,
            Func<Descriptor, TransporteBd> transporte)
        {
            return new AbridorConTransporte(crear, transporte).Abrir;
        }

        /// <summary>Permite al pool saber, antes de abrir, si el canal va cifrado.</summary>
        internal sealed class AbridorConTransporte
        {
            private readonly Func<string, string, DbConnection> _crear;

            public AbridorConTransporte(Func<string, string, DbConnection> crear, Func<Descriptor, TransporteBd> transporte)
            {
                _crear = crear;
                Transporte = transporte;
            }

            public Func<Descriptor, TransporteBd> Transporte { get; }

            public DbConnection Abrir(Descriptor d, string usuario, string secreto)
            {
                TransporteBd canal = Transporte(d);
                DbConnection cx = _crear(d.Motor, Cadena(d, usuario, secreto, canal.Modo, canal.Material));
                try
                {
                    if (d.Motor == "ORACLE")
                    {
                        AperturaOracle.Ejecutar(cx.Open);
                    }
                    else
                    {
                        cx.Open();
                    }
                    return cx;
                }
                catch
                {
                    cx.Dispose();
                    throw;
                }
            }
        }

        public static string Cadena(Descriptor d, string usuario, string secreto,
            ModoTransporte modo, MaterialTlsBd? material)
        {
            bool tls = modo == ModoTransporte.Tls;
            if (tls && material == null)
            {
                throw SinMaterial(d.Motor);
            }
            var cs = new DbConnectionStringBuilder();
            if (d.Motor != "ORACLE") // ODP.NET no admite un nombre propio en la cadena
            {
                cs["Application Name"] = Fuentes.MarcaSesion(d.Empresa, d.Fuente, d.Rol);
            }
            switch (d.Motor)
            {
                case "POSTGRESQL":
                    cs["Host"] = d.Host;
                    cs["Port"] = d.Puerto;
                    cs["Database"] = d.BaseDatos;
                    cs["Username"] = usuario;
                    cs["SSL Mode"] = tls ? "VerifyFull" : "Disable";
                    if (tls)
                    {
                        cs["Root Certificate"] = RutaCa(material!, d.Motor);
                    }
                    break;
                case "MYSQL":
                    cs["Server"] = d.Host;
                    cs["Port"] = d.Puerto;
                    cs["Database"] = d.BaseDatos;
                    cs["User ID"] = usuario;
                    cs["SSL Mode"] = tls ? "VerifyFull" : "None";
                    cs["Allow User Variables"] = "True"; // la identidad viaja en variables @go_*
                    if (tls)
                    {
                        cs["SSL CA"] = RutaCa(material!, d.Motor);
                    }
                    break;
                case "SQLSERVER":
                    cs["Data Source"] = d.Host + "," + d.Puerto;
                    cs["Initial Catalog"] = d.BaseDatos;
                    cs["User ID"] = usuario;
                    if (tls)
                    {
                        cs["Encrypt"] = "Strict"; // TDS 8.0
                        cs["Host Name In Certificate"] = material!.HostNameInCertificate
                            ?? throw new ArgumentException("modo TLS sin hostNameInCertificate (SQL Server)");
                        if (material.CertificadoServidor != null)
                        {
                            cs["Server Certificate"] = Path.GetFullPath(material.CertificadoServidor);
                        }
                    }
                    else
                    {
                        // SQL Server cifra siempre el login: en claro se acepta su certificado autofirmado.
                        cs["Encrypt"] = "False";
                        cs["Trust Server Certificate"] = "True";
                    }
                    break;
                case "ORACLE":
                    cs["Data Source"] = (tls ? "tcps://" : "//") + d.Host + ":" + d.Puerto + "/" + d.BaseDatos;
                    cs["User Id"] = usuario;
                    break;
                default:
                    throw new ArgumentException("motor no soportado: " + d.Motor);
            }
            cs["Password"] = secreto;
            cs["Pooling"] = "False";
            return cs.ConnectionString;
        }

        private static string RutaCa(MaterialTlsBd m, string motor) =>
            Path.GetFullPath(m.CaPem ?? throw new ArgumentException("modo TLS sin CA PEM (" + motor + ")"));

        private static ArgumentException SinMaterial(string que) =>
            new("modo TLS para " + que + " sin MaterialTlsBd: no se puede verificar al servidor");
    }

    /// <summary>
    /// Deja que la primera ejecucion correcta del proceso vaya sola; despues no estorba. El driver de
    /// Oracle anterior a 23.26 puede fallar y perder una sesion si las primeras aperturas de un proceso
    /// se cruzan (medicion en <c>docs/gobierno/g1/paridad-sdk.md</c>).
    /// </summary>
    internal sealed class PrimeraASolas
    {
        private readonly object _puerta = new();
        private readonly TimeSpan _paciencia;
        private volatile bool _hecha;

        /// <param name="paciencia">Con la BD caida nadie espera turno mas que esto: sigue sin el.</param>
        public PrimeraASolas(TimeSpan paciencia)
        {
            _paciencia = paciencia;
        }

        public void Ejecutar(Action abrir)
        {
            if (!_hecha && Monitor.TryEnter(_puerta, _paciencia))
            {
                try
                {
                    if (!_hecha)
                    {
                        abrir();
                        _hecha = true;
                        return;
                    }
                }
                finally
                {
                    Monitor.Exit(_puerta);
                }
            }
            abrir();
        }
    }

    /// <summary>
    /// Borde del canal Valkey: conexion en claro o por TLS 1.3 exacto con cadena y nombre verificados.
    /// Si el servidor no es de confianza, la conexion falla; nunca cae a texto claro.
    /// </summary>
    public static class BordeValkey
    {
        private const int TimeoutMs = 4000;

        /// <param name="confianza">CA de confianza; obligatoria en TLS, ignorada en claro</param>
        public static ConnectionMultiplexer Crear(string host, int puerto, ModoTransporte modo,
            X509Certificate2Collection? confianza) =>
            ConnectionMultiplexer.Connect(Opciones(host, puerto, modo, confianza));

        /// <summary>Las opciones de <see cref="Crear"/>, para completarlas (usuario, clave, base).</summary>
        public static ConfigurationOptions Opciones(string host, int puerto, ModoTransporte modo,
            X509Certificate2Collection? confianza)
        {
            var o = new ConfigurationOptions
            {
                EndPoints = { { host, puerto } },
                ConnectTimeout = TimeoutMs,
                SyncTimeout = TimeoutMs,
                AsyncTimeout = TimeoutMs,
                AbortOnConnectFail = true,
                Ssl = modo == ModoTransporte.Tls
            };
            if (o.Ssl)
            {
                SslClientAuthenticationOptions _ = Tls13.Opciones(host, confianza, "Valkey"); // valida ya
                o.SslHost = host;
                o.SslProtocols = SslProtocols.Tls13;
                o.SslClientAuthenticationOptions = h => Tls13.Opciones(h, confianza, "Valkey");
            }
            return o;
        }
    }

    /// <summary>
    /// Borde del canal OpenBao: esquema http/https y <see cref="HttpClient"/> segun el modo, con el
    /// <see cref="ProveedorCredencialOpenBao"/> ya cableado.
    /// </summary>
    public static class BordeOpenBao
    {
        private static readonly TimeSpan ConnectTimeout = TimeSpan.FromSeconds(4);

        /// <param name="confianza">CA de OpenBao; obligatoria en TLS, ignorada en claro</param>
        /// <param name="requestTimeout">tope por peticion (fail-closed); null = sin tope</param>
        public static ProveedorCredencialOpenBao Crear(string host, int puerto, string token, ModoTransporte modo,
            X509Certificate2Collection? confianza, TimeSpan? requestTimeout)
        {
            string esquema = modo == ModoTransporte.Tls ? "https" : "http";
            return new ProveedorCredencialOpenBao($"{esquema}://{host}:{puerto}", token,
                ClienteHttp(modo, confianza, requestTimeout));
        }

        public static HttpClient ClienteHttp(ModoTransporte modo, X509Certificate2Collection? confianza,
            TimeSpan? requestTimeout = null)
        {
            var h = new SocketsHttpHandler
            {
                ConnectTimeout = ConnectTimeout,
                AllowAutoRedirect = false // como en Java: el token no sigue a una redireccion
            };
            if (modo == ModoTransporte.Tls)
            {
                h.SslOptions = Tls13.Opciones(null, confianza, "OpenBao"); // el nombre lo pone HttpClient
            }
            return new HttpClient(h) { Timeout = requestTimeout ?? Timeout.InfiniteTimeSpan };
        }
    }

    /// <summary>TLS 1.3 exacto (GO-19) que solo confia en las CA indicadas, no en las del sistema.</summary>
    internal static class Tls13
    {
        public static SslClientAuthenticationOptions Opciones(string? host, X509Certificate2Collection? confianza,
            string canal)
        {
            if (confianza == null || confianza.Count == 0)
            {
                throw new ArgumentException("modo TLS para " + canal + " sin CA de confianza: no se puede verificar");
            }
            var cadena = new X509ChainPolicy
            {
                TrustMode = X509ChainTrustMode.CustomRootTrust,
                RevocationMode = X509RevocationMode.NoCheck // CA privada sin CRL/OCSP; igual que Java por defecto
            };
            cadena.CustomTrustStore.AddRange(confianza);
            return new SslClientAuthenticationOptions
            {
                TargetHost = host,
                EnabledSslProtocols = SslProtocols.Tls13,
                CertificateChainPolicy = cadena
            };
        }
    }
}
