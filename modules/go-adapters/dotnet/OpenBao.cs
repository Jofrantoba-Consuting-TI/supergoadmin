using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Net.Http.Json;
using System.Text.Json;
using System.Threading.Tasks;
using Jofrantoba.Go.Adapters.Gobierno;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;

namespace Jofrantoba.Go.Adapters.OpenBao
{
    /// <summary>
    /// Entrada a OpenBao con el <b>certificado</b> de la aplicacion, sin token fijo: OpenBao comprueba quien es y solo le da
    /// lo suyo. Se comparte entre <see cref="ProveedorCredencialOpenBao"/> y el revocador.
    /// <para>Al vencer un token, OpenBao <b>borra los usuarios de BD que creo</b>. Por eso cada token se usa solo durante la
    /// primera mitad de su vida, y ninguna credencial se declara vigente mas alla de el.</para>
    /// </summary>
    public sealed class SesionOpenBao
    {
        internal sealed record Token(string Valor, string Base, HttpClient Http, DateTimeOffset Obtenido, DateTimeOffset Expira);

        private readonly object _candado = new();
        private readonly MaterialMtls _identidad;
        private readonly string _rol;
        private readonly TimeSpan _espera;
        private readonly string[] _bases;
        private int _base; // la ultima que respondio
        private Token? _actual;

        /// <param name="direccion">por ejemplo <c>https://openbao:8200</c></param>
        /// <param name="rol">el de <c>auth/cert</c> de esta aplicacion, por ejemplo <c>prod.tiendapay.pagos-api</c></param>
        /// <param name="espera">por peticion</param>
        public SesionOpenBao(Uri direccion, MaterialMtls identidad, string rol, TimeSpan espera)
            : this(new[] { direccion }, identidad, rol, espera)
        {
        }

        /// <param name="direcciones">los nodos del cluster: si uno no responde, se sigue con el siguiente</param>
        public SesionOpenBao(IReadOnlyList<Uri> direcciones, MaterialMtls identidad, string rol, TimeSpan espera)
        {
            if (direcciones.Count == 0 || direcciones.Any(d => d.Scheme != Uri.UriSchemeHttps))
            {
                throw new ArgumentException("con certificado, OpenBao se consulta por https", nameof(direcciones));
            }
            _bases = direcciones.Select(d => d.ToString().TrimEnd('/')).ToArray();
            _identidad = identidad;
            _rol = rol;
            _espera = espera;
        }

        /// <summary>
        /// Hace <paramref name="pedido"/> con un token vigente. Si OpenBao lo rechaza (null), quiza porque un administrador
        /// anulo el token, repite una vez con otro. Si el nodo no responde, sigue con los demas.
        /// </summary>
        internal T? Con<T>(Func<Token, T?> pedido) where T : class
        {
            for (int i = 1; ; i++)
            {
                Token? t = null;
                try
                {
                    t = Vigente();
                    T? r = pedido(t);
                    return r is null && Descartar(t) ? pedido(Vigente()) : r;
                }
                catch (ProveedorCredencialOpenBao.CredencialOpenBaoException e)
                    when (i < _bases.Length && e.InnerException is (HttpRequestException or OperationCanceledException or IOException))
                {
                    Siguiente(t);
                }
            }
        }

        /// <summary>El token sirve en cualquier nodo: solo cambia a cual se le pregunta.</summary>
        private void Siguiente(Token? t)
        {
            lock (_candado)
            {
                if (t is null || _actual is null || t.Base == _actual.Base) // si otro hilo ya cambio, no se cambia dos veces
                {
                    _base = (_base + 1) % _bases.Length;
                    _actual = _actual is null ? null : _actual with { Base = _bases[_base] };
                }
            }
        }

        private Token Vigente()
        {
            lock (_candado)
            {
                if (_actual is null || DateTimeOffset.UtcNow > _actual.Obtenido + (_actual.Expira - _actual.Obtenido) / 2)
                {
                    _actual = Entrar();
                }
                return _actual;
            }
        }

        /// <summary>OpenBao rechazo <paramref name="t"/>: pudo ser anulado. Devuelve si vale la pena repetir con otro.</summary>
        private bool Descartar(Token t)
        {
            lock (_candado)
            {
                if (t.Obtenido > DateTimeOffset.UtcNow.AddSeconds(-5))
                {
                    return false; // recien obtenido: el rechazo es por permisos
                }
                if (t.Valor == _actual?.Valor)
                {
                    _actual = null;
                }
                return true;
            }
        }

        private Token Entrar()
        {
            DateTimeOffset antes = DateTimeOffset.UtcNow;
            try
            {
                // Un cliente nuevo por entrada: una conexion reutilizada presentaria el certificado con que se abrio, quiza ya
                // vencido. El anterior termina lo que tenga en curso y lo recoge el recolector.
                var http = new HttpClient(new SocketsHttpHandler
                {
                    SslOptions = _identidad.Opciones(),
                    AllowAutoRedirect = false,
                    ConnectTimeout = _espera,
                }) { Timeout = _espera };
                using var req = new HttpRequestMessage(HttpMethod.Post, _bases[_base] + "/v1/auth/cert/login") { Content = JsonContent.Create(new { name = _rol }) };
                using HttpResponseMessage r = http.Send(req);
                if ((int)r.StatusCode >= 500)
                {
                    throw new HttpRequestException($"OpenBao respondio {(int)r.StatusCode}"); // sellado o sin lider: quiza otro nodo pueda
                }
                if (r.StatusCode != HttpStatusCode.OK)
                {
                    throw new ProveedorCredencialOpenBao.CredencialOpenBaoException(
                        $"OpenBao no acepto el certificado de la aplicacion para '{_rol}' ({(int)r.StatusCode})");
                }
                using JsonDocument d = JsonDocument.Parse(r.Content.ReadAsStream());
                JsonElement auth = d.RootElement.GetProperty("auth");
                string? valor = auth.GetProperty("client_token").GetString();
                long dura = auth.GetProperty("lease_duration").GetInt64();
                if (string.IsNullOrEmpty(valor) || dura <= 0)
                {
                    throw new ProveedorCredencialOpenBao.CredencialOpenBaoException("respuesta de inicio de sesion incompleta");
                }
                return new Token(valor, _bases[_base], http, antes, antes.AddSeconds(dura));
            }
            catch (Exception e) when (e is HttpRequestException or OperationCanceledException or JsonException
                or KeyNotFoundException or IOException or System.Security.Cryptography.CryptographicException)
            {
                throw new ProveedorCredencialOpenBao.CredencialOpenBaoException("no se pudo iniciar sesion en OpenBao", e);
            }
        }
    }

    /// <summary>
    /// Adaptador Control-Out de <see cref="IProveedorCredencial"/> sobre <b>OpenBao</b> (ADR-016),
    /// motor de secretos <b>database</b>: cada llamada emite una credencial <b>dinamica y efimera</b>
    /// (usuario/clave de BD con lease y TTL), validada por SPK-02. Reemplazo directo del proveedor
    /// doble, sin tocar Process. Paridad con el Java.
    ///
    /// <para>La ruta se deriva de <see cref="Descriptor.SecretoRef"/> (p.ej.
    /// <c>openbao:database/creds/rol-empresa-a</c>); el secreto nunca se persiste aqui.</para>
    /// </summary>
    public sealed class ProveedorCredencialOpenBao : IProveedorCredencial
    {
        private readonly HttpClient _http;
        private readonly string _baseUrl;
        private readonly string _token = "";         // fijo; vacio si se entra con certificado
        private readonly SesionOpenBao? _sesion;  // null si el token es fijo

        public ProveedorCredencialOpenBao(string baseUrl, string token, HttpClient? http = null)
        {
            _baseUrl = baseUrl.EndsWith("/") ? baseUrl.Substring(0, baseUrl.Length - 1) : baseUrl;
            _token = token;
            _http = http ?? new HttpClient();
        }

        /// <summary>Con el certificado de la aplicacion, sin token fijo.</summary>
        public ProveedorCredencialOpenBao(SesionOpenBao sesion)
        {
            _baseUrl = "";
            _sesion = sesion;
            _http = null!;
        }

        public CredencialEfimera Obtener(Descriptor descriptor)
        {
            string ruta = RutaDesde(descriptor.SecretoRef);
            CredencialEfimera? c;
            if (_sesion is null)
            {
                c = Pedir(_baseUrl, ruta, _http, _token);
            }
            else
            {
                c = _sesion.Con(t => Pedir(t.Base, ruta, t.Http, t.Valor) is not { } x ? null
                    : x.ExpiraEn > t.Expira ? x with { ExpiraEn = t.Expira } : x);
            }
            return c ?? throw new CredencialOpenBaoException($"OpenBao respondio 403 en {ruta}");
        }

        public IReadOnlyList<string> ProblemasProduccion() => _sesion != null ? Array.Empty<string>()
            : new[] { "OpenBao con token fijo: cualquier aplicacion que lo tenga obtiene las mismas credenciales" };

        /// <summary>null si OpenBao no lo permite (403).</summary>
        private static CredencialEfimera? Pedir(string direccion, string ruta, HttpClient http, string token)
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, direccion + "/v1/" + ruta);
            req.Headers.Add("X-Vault-Token", token);

            HttpResponseMessage resp;
            string body;
            try
            {
                resp = http.Send(req); // un OpenBao colgado no bloquea la emision -> fail-closed (via HttpClient.Timeout)
                using (resp)
                {
                    body = resp.Content.ReadAsStringAsync().GetAwaiter().GetResult();
                    if (resp.StatusCode == HttpStatusCode.Forbidden)
                    {
                        return null;
                    }
                    if ((int)resp.StatusCode >= 500)
                    {
                        throw new HttpRequestException($"OpenBao respondio {(int)resp.StatusCode}");
                    }
                    if ((int)resp.StatusCode != 200)
                    {
                        throw new CredencialOpenBaoException($"OpenBao respondio {(int)resp.StatusCode} en {ruta}");
                    }
                    return Parsear(body);
                }
            }
            catch (Exception e) when (e is HttpRequestException or TaskCanceledException or OperationCanceledException)
            {
                throw new CredencialOpenBaoException("fallo al obtener credencial dinamica", e);
            }
        }

        private static CredencialEfimera Parsear(string body)
        {
            using JsonDocument doc = JsonDocument.Parse(body);
            JsonElement root = doc.RootElement;
            if (!root.TryGetProperty("data", out JsonElement data) || data.ValueKind != JsonValueKind.Object)
            {
                throw new CredencialOpenBaoException("respuesta sin data");
            }
            string? usuario = Texto(data, "username");
            string? secreto = Texto(data, "password");
            if (usuario is null || secreto is null)
            {
                throw new CredencialOpenBaoException("respuesta sin username/password");
            }
            string leaseId = Texto(root, "lease_id") ?? "";
            long ttl = root.TryGetProperty("lease_duration", out JsonElement d) && d.ValueKind == JsonValueKind.Number
                ? d.GetInt64()
                : 0;
            return new CredencialEfimera(usuario, secreto.ToCharArray(), leaseId, DateTimeOffset.UtcNow.AddSeconds(ttl));
        }

        private static string? Texto(JsonElement obj, string campo) =>
            obj.TryGetProperty(campo, out JsonElement v) && v.ValueKind == JsonValueKind.String ? v.GetString() : null;

        /// <summary>
        /// <c>openbao:database/creds/rol</c> | <c>vault:...</c> | <c>database/creds/rol</c> -> ruta API.
        /// </summary>
        public static string RutaDesde(string? secretoRef)
        {
            if (string.IsNullOrWhiteSpace(secretoRef))
            {
                throw new CredencialOpenBaoException("secretoRef vacio en el descriptor");
            }
            string s = secretoRef.Trim();
            if (s.StartsWith("openbao:"))
            {
                s = s.Substring("openbao:".Length);
            }
            else if (s.StartsWith("vault:"))
            {
                s = s.Substring("vault:".Length);
            }
            return s.StartsWith("/") ? s.Substring(1) : s;
        }

        /// <summary>Falla al emitir la credencial dinamica (fail-closed).</summary>
        public sealed class CredencialOpenBaoException : Exception
        {
            public CredencialOpenBaoException(string msg) : base(msg) { }
            public CredencialOpenBaoException(string msg, Exception causa) : base(msg, causa) { }
        }
    }
}
