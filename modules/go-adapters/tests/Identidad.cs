using System;
using System.Collections.Generic;
using System.Net;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Threading;
using System.Threading.Tasks;
using Jofrantoba.Go.Adapters.Identidad;
using Jofrantoba.Go.Adapters.Transporte;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Microsoft.IdentityModel.Tokens;
using Xunit;

namespace Jofrantoba.Go.Adapters.Tests
{
    /// <summary>Tokens reales contra un servidor de claves simulado. Paridad con VerificadorIdentidadJwtTest.</summary>
    public class IdentidadTests
    {
        private const string Emisor = "https://idp.lab/realms/go";

        private sealed class Idp : HttpMessageHandler
        {
            public (string Kid, RSA Clave) Publicada;
            public int Lecturas;

            protected override HttpResponseMessage Send(HttpRequestMessage r, CancellationToken ct)
            {
                Lecturas++;
                RSAParameters p = Publicada.Clave.ExportParameters(false);
                string json = JsonSerializer.Serialize(new
                {
                    keys = new[] { new { kty = "RSA", use = "sig", kid = Publicada.Kid,
                        n = Base64UrlEncoder.Encode(p.Modulus), e = Base64UrlEncoder.Encode(p.Exponent) } }
                });
                return new HttpResponseMessage(HttpStatusCode.OK) { Content = new StringContent(json) };
            }

            protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage r, CancellationToken ct) =>
                Task.FromResult(Send(r, ct));
        }

        private readonly RSA _clave = RSA.Create(2048);
        private readonly Idp _idp = new();
        private readonly VerificadorIdentidadJwt _verificador;

        public IdentidadTests()
        {
            _idp.Publicada = ("k1", _clave);
            _verificador = new VerificadorIdentidadJwt(new Uri("http://idp.lab/certs"), Emisor, "mi-app",
                ClaimsIdentidad.Keycloak(), ModoTransporte.Plano, new HttpClient(_idp));
        }

        private static string Token(string alg, string kid, Func<byte[], byte[]> firmar, Action<Dictionary<string, object?>>? cambio)
        {
            long ahora = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
            var c = new Dictionary<string, object?>
            {
                ["iss"] = Emisor, ["aud"] = "mi-app", ["sub"] = "ana", ["tenant"] = "empresa-a",
                ["realm_access"] = new { roles = new[] { "lectura", "ventas" } }, ["iat"] = ahora, ["exp"] = ahora + 300,
            };
            cambio?.Invoke(c);
            string cuerpo = Base64UrlEncoder.Encode(JsonSerializer.Serialize(new { alg, typ = "JWT", kid }))
                + "." + Base64UrlEncoder.Encode(JsonSerializer.Serialize(c));
            return cuerpo + "." + Base64UrlEncoder.Encode(firmar(Encoding.ASCII.GetBytes(cuerpo)));
        }

        private static string Firmar(RSA k, Action<Dictionary<string, object?>>? cambio = null, string kid = "k1") =>
            Token("RS256", kid, b => k.SignData(b, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1), cambio);

        private void Rechaza(string token) =>
            Assert.Throws<IdentidadRechazadaException>(() => _verificador.Verificar(token));

        [Fact]
        public void Acepta_un_token_valido_y_extrae_la_identidad()
        {
            IdentidadVerificada i = _verificador.Verificar(Firmar(_clave));
            Assert.Equal(("ana", "empresa-a"), (i.Usuario, i.Empresa));
            Assert.True(i.Roles.SetEquals(new[] { "lectura", "ventas" }));
        }

        [Fact]
        public void Rechaza_lo_que_no_es_para_esta_app_o_no_esta_vigente()
        {
            long ahora = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
            Rechaza(Firmar(_clave, c => c["iss"] = "https://otro.lab"));
            Rechaza(Firmar(_clave, c => c["aud"] = "otra-app"));
            Rechaza(Firmar(_clave, c => c.Remove("aud")));
            Rechaza(Firmar(_clave, c => c["exp"] = ahora - 120));
            Rechaza(Firmar(_clave, c => c.Remove("exp")));
            Rechaza(Firmar(_clave, c => c.Remove("iat")));
            Rechaza(Firmar(_clave, c => c["nbf"] = ahora + 300));
        }

        [Fact]
        public void Rechaza_firmas_que_no_son_del_idp()
        {
            Rechaza(Firmar(RSA.Create(2048)));
            Rechaza(Token("none", "k1", _ => Array.Empty<byte>(), null));
            // Clasico: firmar con HMAC usando la clave publica como secreto.
            Rechaza(Token("HS256", "k1", b => HMACSHA256.HashData(_clave.ExportSubjectPublicKeyInfo(), b), null));
            Rechaza("no-es-un-token");
        }

        [Fact]
        public void Sin_empresa_se_rechaza_y_sin_roles_queda_sin_ninguno()
        {
            Rechaza(Firmar(_clave, c => c.Remove("tenant")));
            Rechaza(Firmar(_clave, c => c["tenant"] = " "));
            Rechaza(Firmar(_clave, c => c["tenant"] = new[] { "empresa-a", "empresa-b" }));
            Assert.Empty(_verificador.Verificar(Firmar(_clave, c => c.Remove("realm_access"))).Roles);
        }

        [Fact]
        public void Si_el_idp_cambia_su_clave_se_lee_la_nueva_sin_dejar_que_tokens_falsos_lo_saturen()
        {
            _verificador.Verificar(Firmar(_clave));
            RSA nueva = RSA.Create(2048);
            _idp.Publicada = ("k2", nueva);
            Assert.Equal("ana", _verificador.Verificar(Firmar(nueva, kid: "k2")).Usuario);
            int lecturas = _idp.Lecturas;
            for (int i = 0; i < 20; i++)
            {
                Rechaza(Firmar(nueva, kid: "inventada-" + i));
            }
            Assert.Equal(lecturas, _idp.Lecturas);
        }

        [Fact]
        public void En_tls_no_se_admiten_claves_por_http() =>
            Assert.Throws<ArgumentException>(() => new VerificadorIdentidadJwt(new Uri("http://idp.lab/certs"), Emisor,
                "mi-app", ClaimsIdentidad.Keycloak(), ModoTransporte.Tls));
    }
}
