using System;
using System.Collections.Generic;
using System.Linq;
using System.Net.Http;
using System.Text.Json;
using Jofrantoba.Go.Adapters.Transporte;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Microsoft.IdentityModel.JsonWebTokens;
using Microsoft.IdentityModel.Tokens;

namespace Jofrantoba.Go.Adapters.Identidad
{
    /// <summary>
    /// De que claims sale cada dato. Un punto entra en un objeto: <c>realm_access.roles</c>.
    /// </summary>
    public sealed record ClaimsIdentidad(string Usuario, string Empresa, string Roles)
    {
        /// <summary>Keycloak; <c>tenant</c> se agrega con un <i>mapper</i> que el usuario no pueda editar.</summary>
        public static ClaimsIdentidad Keycloak() => new("sub", "tenant", "realm_access.roles");
    }

    /// <summary>
    /// <see cref="IVerificadorIdentidad"/> para tokens JWT de un IdP OpenID Connect (Keycloak y similares).
    /// Comprueba firma, emisor, audiencia y vencimiento; las claves publicas se leen del IdP y se renuevan solas.
    /// <para>Solo admite firmas asimetricas. La <b>audiencia</b> debe ser la de esta aplicacion: sin ella, un
    /// token emitido para otra serviria aqui.</para>
    /// </summary>
    public sealed class VerificadorIdentidadJwt : IVerificadorIdentidad
    {
        private static readonly HttpClient ClientePropio = new() { Timeout = TimeSpan.FromSeconds(5) };

        private readonly JsonWebTokenHandler _jwt = new();
        private readonly TokenValidationParameters _reglas;
        private readonly ClaimsIdentidad _claims;
        private readonly ClavesIdp _claves;

        /// <param name="claves">Direccion de las claves publicas del IdP (JWKS).</param>
        /// <param name="modo"><see cref="ModoTransporte.Tls"/> exige https; Plano es solo para laboratorio.</param>
        public VerificadorIdentidadJwt(Uri claves, string emisor, string audiencia, ClaimsIdentidad claims,
            ModoTransporte modo, HttpClient? http = null)
        {
            if (modo == ModoTransporte.Tls && claves.Scheme != Uri.UriSchemeHttps)
            {
                throw new ArgumentException("las claves del IdP deben leerse por https", nameof(claves));
            }
            _claims = claims;
            _claves = new ClavesIdp(claves, http ?? ClientePropio);
            _reglas = new TokenValidationParameters
            {
                ValidIssuer = emisor,
                ValidAudience = audiencia,
                ValidTypes = new[] { "JWT", "at+jwt" },
                ValidAlgorithms = new[] { SecurityAlgorithms.RsaSha256, SecurityAlgorithms.RsaSsaPssSha256, SecurityAlgorithms.EcdsaSha256 },
                RequireExpirationTime = true,
                ClockSkew = TimeSpan.FromMinutes(1),
                IssuerSigningKeyResolver = (_, _, kid, _) => _claves.Buscar(kid),
            };
        }

        public IdentidadVerificada Verificar(string tokenIdp)
        {
            TokenValidationResult r;
            try
            {
                r = _jwt.ValidateTokenAsync(tokenIdp, _reglas).GetAwaiter().GetResult();
                if (!r.IsValid)
                {
                    throw r.Exception;
                }
                using JsonDocument json = JsonDocument.Parse(
                    Base64UrlEncoder.Decode(((JsonWebToken)r.SecurityToken).EncodedPayload));
                JsonElement c = json.RootElement;
                return new IdentidadVerificada(Texto(c, _claims.Usuario), Texto(c, _claims.Empresa),
                    Roles(Valor(c, _claims.Roles)), Hora(c, "iat"), Hora(c, "exp"));
            }
            catch (Exception e)
            {
                throw new IdentidadRechazadaException("token de identidad rechazado", e);
            }
        }

        private static JsonElement? Valor(JsonElement c, string ruta)
        {
            foreach (string paso in ruta.Split('.'))
            {
                if (c.ValueKind != JsonValueKind.Object || !c.TryGetProperty(paso, out JsonElement v))
                {
                    return null;
                }
                c = v;
            }
            return c;
        }

        private static string Texto(JsonElement c, string ruta) =>
            Valor(c, ruta) is { ValueKind: JsonValueKind.String } v && !string.IsNullOrWhiteSpace(v.GetString())
                ? v.GetString()!
                : throw new ArgumentException("falta el claim " + ruta);

        private static DateTimeOffset Hora(JsonElement c, string claim) =>
            Valor(c, claim) is { ValueKind: JsonValueKind.Number } v
                ? DateTimeOffset.FromUnixTimeSeconds((long)v.GetDouble())
                : throw new ArgumentException("falta el claim " + claim);

        private static IReadOnlySet<string> Roles(JsonElement? v) =>
            v is { ValueKind: JsonValueKind.Array } lista
                ? lista.EnumerateArray().Where(x => x.ValueKind == JsonValueKind.String).Select(x => x.GetString()!).ToHashSet()
                : new HashSet<string>();

        /// <summary>
        /// Claves publicas del IdP: se releen cada 5 min y al aparecer una desconocida, con al menos 30 s entre
        /// intentos por ese motivo para que tokens falsos no saturen al IdP.
        /// </summary>
        private sealed class ClavesIdp
        {
            private const long RenovarMs = 5 * 60 * 1000;
            private const long EntreIntentosMs = 30 * 1000;

            private readonly Uri _direccion;
            private readonly HttpClient _http;
            private readonly object _gate = new();
            private IList<SecurityKey> _claves = Array.Empty<SecurityKey>();
            private long _leidas = -RenovarMs;
            private long _buscadas = -EntreIntentosMs;

            public ClavesIdp(Uri direccion, HttpClient http)
            {
                _direccion = direccion;
                _http = http;
            }

            public IEnumerable<SecurityKey> Buscar(string? kid)
            {
                lock (_gate)
                {
                    long ahora = Environment.TickCount64;
                    if (ahora - _leidas >= RenovarMs)
                    {
                        Leer(ahora);
                    }
                    SecurityKey[] halladas = Con(kid);
                    if (halladas.Length == 0 && ahora - _buscadas >= EntreIntentosMs)
                    {
                        _buscadas = ahora;
                        Leer(ahora);
                        halladas = Con(kid);
                    }
                    return halladas;
                }
            }

            private SecurityKey[] Con(string? kid) =>
                _claves.Where(k => string.IsNullOrEmpty(kid) || k.KeyId == kid).ToArray();

            private void Leer(long ahora)
            {
                using HttpResponseMessage r = _http.Send(new HttpRequestMessage(HttpMethod.Get, _direccion));
                r.EnsureSuccessStatusCode();
                using var texto = new System.IO.StreamReader(r.Content.ReadAsStream());
                _claves = new JsonWebKeySet(texto.ReadToEnd()).GetSigningKeys();
                _leidas = ahora;
            }
        }
    }
}
