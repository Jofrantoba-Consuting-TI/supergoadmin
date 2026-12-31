using System;
using System.Net;
using System.Net.Http;
using System.Threading;
using System.Threading.Tasks;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Adapters.OpenBao;
using Jofrantoba.Go.Adapters.Valkey;
using Xunit;

namespace Jofrantoba.Go.Adapters.Tests
{
    // ---- OpenBao: derivacion de ruta (sin Docker). Paridad con ProveedorCredencialOpenBaoRutaTest ----
    public class RutaOpenBaoTests
    {
        [Theory]
        [InlineData("openbao:database/creds/rol-empresa-a", "database/creds/rol-empresa-a")]
        [InlineData("vault:database/creds/x", "database/creds/x")]
        [InlineData("database/creds/x", "database/creds/x")]
        [InlineData("openbao:/database/creds/x", "database/creds/x")]
        public void Deriva_la_ruta_de_la_referencia(string referencia, string esperado)
        {
            Assert.Equal(esperado, ProveedorCredencialOpenBao.RutaDesde(referencia));
        }

        [Fact]
        public void Referencia_vacia_falla()
        {
            Assert.Throws<ProveedorCredencialOpenBao.CredencialOpenBaoException>(
                () => ProveedorCredencialOpenBao.RutaDesde("  "));
        }
    }

    // ---- OpenBao: parseo y fail-closed con un handler HTTP falso (sin Docker) ----
    public class ProveedorOpenBaoParserTests
    {
        private static readonly Descriptor DESCRIPTOR = new(
            "desc-1", "empresa-a", "lectura", "POSTGRESQL",
            "pg-lab", 5432, "appdb", "SET_ROLE", "openbao:database/creds/rol-empresa-a");

        private static ProveedorCredencialOpenBao Con(HandlerFalso h) =>
            new("http://bao-falso:8200", "root", new HttpClient(h));

        [Fact]
        public void Emite_credencial_desde_la_respuesta_y_llama_la_ruta_correcta()
        {
            var h = new HandlerFalso(HttpStatusCode.OK,
                "{\"lease_id\":\"database/creds/rol-empresa-a/abc\",\"lease_duration\":900," +
                "\"data\":{\"username\":\"v-token-rol-xYz\",\"password\":\"s3cr3t-dinamico\"}}");

            CredencialEfimera c = Con(h).Obtener(DESCRIPTOR);

            Assert.Equal("v-token-rol-xYz", c.Usuario);
            Assert.Equal("s3cr3t-dinamico", new string(c.Secreto));
            Assert.Equal("database/creds/rol-empresa-a/abc", c.LeaseId);
            Assert.True(c.ExpiraEn > DateTimeOffset.UtcNow.AddSeconds(800), "TTL ~15m en el futuro");
            // la ruta y el token viajaron correctamente
            Assert.Equal("/v1/database/creds/rol-empresa-a", h.UltimaRuta);
            Assert.Equal("root", h.UltimoToken);
        }

        [Fact]
        public void Respuesta_no_200_falla_cerrado()
        {
            var h = new HandlerFalso(HttpStatusCode.Forbidden, "{\"errors\":[\"permission denied\"]}");
            Assert.Throws<ProveedorCredencialOpenBao.CredencialOpenBaoException>(() => Con(h).Obtener(DESCRIPTOR));
        }

        [Fact]
        public void Respuesta_sin_password_falla_cerrado()
        {
            var h = new HandlerFalso(HttpStatusCode.OK,
                "{\"lease_id\":\"x\",\"lease_duration\":900,\"data\":{\"username\":\"v-token\"}}");
            Assert.Throws<ProveedorCredencialOpenBao.CredencialOpenBaoException>(() => Con(h).Obtener(DESCRIPTOR));
        }

        [Fact]
        public void Error_de_red_falla_cerrado()
        {
            var h = new HandlerFalso(new HttpRequestException("conexion rechazada"));
            Assert.Throws<ProveedorCredencialOpenBao.CredencialOpenBaoException>(() => Con(h).Obtener(DESCRIPTOR));
        }

        private sealed class HandlerFalso : HttpMessageHandler
        {
            private readonly HttpStatusCode _codigo;
            private readonly string? _cuerpo;
            private readonly Exception? _fallo;
            public string? UltimaRuta { get; private set; }
            public string? UltimoToken { get; private set; }

            public HandlerFalso(HttpStatusCode codigo, string cuerpo) { _codigo = codigo; _cuerpo = cuerpo; }
            public HandlerFalso(Exception fallo) { _fallo = fallo; }

            // El adaptador usa HttpClient.Send (sincrono) -> se invoca este Send, no SendAsync.
            protected override HttpResponseMessage Send(HttpRequestMessage request, CancellationToken ct)
            {
                UltimaRuta = request.RequestUri!.AbsolutePath;
                UltimoToken = request.Headers.TryGetValues("X-Vault-Token", out var vs) ? string.Join("", vs) : null;
                if (_fallo != null)
                {
                    throw _fallo;
                }
                return new HttpResponseMessage(_codigo) { Content = new StringContent(_cuerpo!) };
            }

            protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken ct)
            {
                try
                {
                    return Task.FromResult(Send(request, ct));
                }
                catch (Exception e)
                {
                    return Task.FromException<HttpResponseMessage>(e);
                }
            }
        }
    }

    // ---- Valkey: round-trip del marco binario interno (sin Docker) ----
    public class MarcoConcesionTests
    {
        [Fact]
        public void La_concesion_lleva_la_fuente_solo_si_no_es_la_principal()
        {
            var principal = new Concesion("c", "e", "r", "u",
                DateTimeOffset.FromUnixTimeMilliseconds(1), DateTimeOffset.FromUnixTimeMilliseconds(2));
            Concesion rrhh = principal with { Fuente = "rrhh" };
            string Texto(Concesion c) => System.Text.Encoding.UTF8.GetString(MarcoConcesion.Serializar(c)).Replace('\u001f', '|');
            Assert.Equal("c|e|r|u|1|2|rrhh", Texto(rrhh)); // igual que en Java
            Assert.Equal("c|e|r|u|1|2", Texto(principal));
            Assert.Equal(rrhh, MarcoConcesion.Deserializar(MarcoConcesion.Serializar(rrhh)));
            Assert.Equal(principal, MarcoConcesion.Deserializar(MarcoConcesion.Serializar(principal)));
        }

        [Fact]
        public void Serializa_y_deserializa_la_concesion_sin_perdida()
        {
            var ahora = DateTimeOffset.FromUnixTimeMilliseconds(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
            var c = new Concesion("c-1", "empresa-a", "lectura", "ana@empresa-a", ahora, ahora.AddMinutes(15));

            Concesion r = MarcoConcesion.Deserializar(MarcoConcesion.Serializar(c));

            Assert.Equal(c, r); // record => igualdad estructural; epoch-millis exactos
        }

        [Fact]
        public void Empaqueta_y_desempaqueta_nonce_aad_y_ciphertext()
        {
            byte[] nonce = new byte[12];
            for (int i = 0; i < 12; i++) nonce[i] = (byte)(i + 1);
            byte[] aad = System.Text.Encoding.UTF8.GetBytes("empresa-a|concesion");
            byte[] ct = { 9, 8, 7, 6, 5, 4, 3, 2, 1, 0, 42 };

            byte[] blob = MarcoConcesion.Empaquetar(nonce, aad, ct);
            MarcoConcesion.Desempaquetado d = MarcoConcesion.Desempaquetar(blob);

            Assert.Equal(nonce, d.Nonce);
            Assert.Equal(aad, d.Aad);
            Assert.Equal(ct, d.Ciphertext);
            // formato: [nonce(12)][aadLen(2 BE)][aad][ct]
            Assert.Equal(12 + 2 + aad.Length + ct.Length, blob.Length);
            Assert.Equal((byte)(aad.Length >> 8), blob[12]);
            Assert.Equal((byte)(aad.Length & 0xFF), blob[13]);
        }
    }
}
