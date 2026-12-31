using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Net.Security;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text.Json;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;

namespace Jofrantoba.Go.Adapters.Gobierno
{
    /// <summary>
    /// Identidad criptografica de un proceso: certificado, clave y CA de confianza en archivos PEM, como los entrega un
    /// agente SPIFFE. Los certificados duran poco: si los archivos cambian, se usan los nuevos <b>sin reiniciar</b>.
    /// </summary>
    /// <param name="Certificado">cadena del proceso, primero la suya</param>
    /// <param name="Clave">PKCS#8 sin cifrar; debe poder leerla solo este proceso</param>
    /// <param name="Confianza">CA (una o varias) del plano de control</param>
    public sealed record MaterialMtls(string Certificado, string Clave, string Confianza)
    {
        internal string Huella() => string.Join("|", new[] { Certificado, Clave, Confianza }
            .Select(f => File.GetLastWriteTimeUtc(f).Ticks.ToString(CultureInfo.InvariantCulture)));

        internal SslClientAuthenticationOptions Opciones()
        {
            using X509Certificate2 pem = X509Certificate2.CreateFromPemFile(Certificado, Clave);
            var cadena = new X509Certificate2Collection();
            cadena.ImportFromPemFile(Certificado);
            cadena.RemoveAt(0);
            var cas = new X509Certificate2Collection();
            cas.ImportFromPemFile(Confianza);
            if (cas.Count == 0)
            {
                throw new CryptographicException("no hay certificados de confianza");
            }
            var politica = new X509ChainPolicy { TrustMode = X509ChainTrustMode.CustomRootTrust, RevocationMode = X509RevocationMode.NoCheck };
            politica.CustomTrustStore.AddRange(cas);
            return new SslClientAuthenticationOptions
            {
                // Windows no presenta una clave efimera: hay que pasarla por PKCS#12.
                ClientCertificateContext = SslStreamCertificateContext.Create(
                    X509CertificateLoader.LoadPkcs12(pem.Export(X509ContentType.Pkcs12), null), cadena, offline: true),
                CertificateChainPolicy = politica,
                EnabledSslProtocols = System.Security.Authentication.SslProtocols.Tls13, // GO-19
                // Una sesion reanudada conserva el certificado con que empezo.
                AllowTlsResume = false,
            };
        }
    }

    /// <summary><see cref="IClienteGobierno"/> por HTTPS con certificado de cliente: ese certificado es la identidad de la aplicacion.</summary>
    public sealed class ClienteGobiernoHttp : IClienteGobierno, IDisposable
    {
        private readonly object _candado = new();
        private readonly Uri _direccion;
        private readonly MaterialMtls _identidad;
        private readonly TimeSpan _espera;
        private HttpClient _http;
        private string _huella;
        private long _revisado = Stopwatch.GetTimestamp();

        /// <param name="direccion">del servicio, por ejemplo <c>https://go-gobierno:8443</c></param>
        /// <param name="espera">por consulta; 3 s si no se indica</param>
        public ClienteGobiernoHttp(Uri direccion, MaterialMtls identidad, TimeSpan? espera = null)
        {
            if (direccion.Scheme != Uri.UriSchemeHttps)
            {
                throw new ArgumentException("el plano de control se consulta por https", nameof(direccion));
            }
            _direccion = direccion;
            _identidad = identidad;
            _espera = espera ?? TimeSpan.FromSeconds(3);
            _huella = identidad.Huella();
            _http = Nuevo();
        }

        private HttpClient Nuevo() => new(new SocketsHttpHandler
        {
            SslOptions = _identidad.Opciones(),
            AllowAutoRedirect = false,
            UseProxy = false,
            ConnectTimeout = _espera,
        }) { Timeout = _espera };

        private HttpClient Http()
        {
            lock (_candado)
            {
                if (Stopwatch.GetElapsedTime(_revisado) > TimeSpan.FromSeconds(1))
                {
                    _revisado = Stopwatch.GetTimestamp();
                    try
                    {
                        string h = _identidad.Huella();
                        if (h != _huella)
                        {
                            _http = Nuevo(); // el anterior termina lo que tenga en curso y lo recoge el recolector
                            _huella = h;
                        }
                    }
                    catch (Exception e) when (e is IOException or CryptographicException) // a medio escribir: se sigue con la anterior
                    {
                        Trace.TraceWarning("no se pudo releer la identidad mTLS: " + e.Message);
                    }
                }
                return _http;
            }
        }

        /// <summary>
        /// Credenciales de BD entregadas por el plano de control, y solo con una concesion vigente. La aplicacion no necesita
        /// ningun permiso en OpenBao. Cada credencial cuenta contra el limite de la base hasta que se revoca: hay que pasar el
        /// mismo objeto a <c>OpcionesRotacion</c> para que se devuelva al cerrar la conexion.
        /// </summary>
        public CredencialesGobierno Credenciales() => new(this);

        public sealed class CredencialesGobierno : IProveedorCredencial, IRevocadorCredencial
        {
            private readonly ClienteGobiernoHttp _g;

            internal CredencialesGobierno(ClienteGobiernoHttp g) { _g = g; }

            public CredencialEfimera Obtener(Descriptor d)
            {
                using JsonDocument r = Enviar("/v1/credentials", new { tenant = d.Empresa, dataSource = d.Fuente, accessProfile = d.Rol });
                JsonElement n = r.RootElement;
                return new CredencialEfimera(n.GetProperty("username").GetString()!, n.GetProperty("password").GetString()!.ToCharArray(),
                    n.GetProperty("credential").GetString()!, n.GetProperty("expiresAt").GetDateTimeOffset());
            }

            public void Revocar(string leaseId)
            {
                if (!string.IsNullOrWhiteSpace(leaseId))
                {
                    Enviar("/v1/credentials/revoke", new { credential = leaseId }).Dispose();
                }
            }

            private JsonDocument Enviar(string ruta, object cuerpo)
            {
                using var pedido = new HttpRequestMessage(HttpMethod.Post, new Uri(_g._direccion, ruta))
                {
                    Content = new ByteArrayContent(JsonSerializer.SerializeToUtf8Bytes(cuerpo)),
                };
                pedido.Content.Headers.ContentType = new("application/json");
                try
                {
                    using HttpResponseMessage r = _g.Http().Send(pedido);
                    return (int)r.StatusCode switch
                    {
                        200 => JsonDocument.Parse(r.Content.ReadAsStream()),
                        403 => throw new CredencialNegadaException("el plano de control no concede esa credencial"),
                        429 => throw new CredencialNegadaException("la base llego a su limite de conexiones"),
                        int s => throw new InvalidOperationException($"el plano de control respondio {s}"),
                    };
                }
                catch (Exception e) when (e is HttpRequestException or OperationCanceledException or JsonException)
                {
                    throw new InvalidOperationException("no se pudo consultar al plano de control", e);
                }
            }
        }

        /// <summary>El plano de control respondio que no: sin concesion vigente, o sin lugar en la base.</summary>
        public sealed class CredencialNegadaException : InvalidOperationException
        {
            public CredencialNegadaException(string mensaje) : base(mensaje) { }
        }

        public IReadOnlyList<Autorizacion?> Autorizar(IReadOnlyList<AmbitoAcceso> ambitos)
        {
            byte[] cuerpo = JsonSerializer.SerializeToUtf8Bytes(new
            {
                scopes = ambitos.Select(a => new
                {
                    tenant = a.Empresa,
                    databaseService = a.Servicio,
                    accessProfile = a.Perfil,
                    accessMode = a.Maquina ? "machine" : "user",
                }),
            });
            using var pedido = new HttpRequestMessage(HttpMethod.Post, new Uri(_direccion, "/v1/authorizations")) { Content = new ByteArrayContent(cuerpo) };
            pedido.Content.Headers.ContentType = new("application/json");
            try
            {
                using HttpResponseMessage r = Http().Send(pedido);
                if (r.StatusCode != HttpStatusCode.OK)
                {
                    throw new InvalidOperationException($"el plano de control respondio {(int)r.StatusCode}");
                }
                using JsonDocument d = JsonDocument.Parse(r.Content.ReadAsStream());
                Autorizacion?[] l = d.RootElement.GetProperty("authorizations").EnumerateArray().Select(Leer).ToArray();
                return l.Length == ambitos.Count ? l : throw new InvalidOperationException("respuesta incompleta del plano de control");
            }
            catch (Exception e) when (e is HttpRequestException or OperationCanceledException or JsonException or KeyNotFoundException)
            {
                throw new InvalidOperationException("no se pudo consultar al plano de control", e);
            }
        }

        private static Autorizacion? Leer(JsonElement n)
        {
            if (!n.GetProperty("allowed").GetBoolean())
            {
                return null;
            }
            string Texto(string campo) => n.GetProperty(campo).GetString() ?? throw new JsonException("falta " + campo);
            return new Autorizacion(Texto("grant"), Texto("workload"), Texto("environment"), Texto("dataSource"),
                n.GetProperty("operations").EnumerateArray().Select(o => o.GetString()!).ToHashSet(),
                n.GetProperty("policyVersion").GetInt32(), n.GetProperty("grantExpiresAt").GetDateTimeOffset(),
                TimeSpan.FromMilliseconds(n.GetProperty("ttlMillis").GetInt64()));
        }

        public void Dispose() => _http.Dispose();
    }
}
