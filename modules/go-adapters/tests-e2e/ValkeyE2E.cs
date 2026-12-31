using System;
using System.IO;
using System.Linq;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Threading;
using System.Threading.Tasks;
using Jofrantoba.Go.Adapters.Valkey;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.ControlPlane.Proceso;
using Jofrantoba.Go.Crypto;
using StackExchange.Redis;
using Testcontainers.Redis;
using Xunit;

// Contenedores reales -> correr en serie (no en paralelo).
[assembly: CollectionBehavior(DisableTestParallelization = true)]

namespace Jofrantoba.Go.Adapters.E2E
{
    internal static class Llaves
    {
        public static readonly byte[] KIndex = Encoding.UTF8.GetBytes("indice-lab-32-bytes-xxxxxxxxxxxx");
        public static readonly byte[] KSeal = Encoding.UTF8.GetBytes("sello-lab-32-bytes-aes256-xxxxxx");

        public static Concesion Concesion(string usuario, TimeSpan ttl)
        {
            var ahora = DateTimeOffset.UtcNow;
            return new Concesion(Guid.NewGuid().ToString(), "empresa-a", "lectura", usuario, ahora, ahora.Add(ttl));
        }
    }

    /// <summary>Integracion del adaptador Valkey contra un Valkey real (Testcontainers).</summary>
    public sealed class RegistroConcesionValkeyE2E : IAsyncLifetime
    {
        private const string PREFIJO = "go:concesion:";
        private readonly RedisContainer _c = new RedisBuilder().WithImage("valkey/valkey:8.1-alpine").Build();
        private ConnectionMultiplexer _mux = default!;
        private IDatabase _db = default!;
        private RegistroConcesionValkey _registro = default!;

        public async Task InitializeAsync()
        {
            await _c.StartAsync();
            var opciones = ConfigurationOptions.Parse(_c.GetConnectionString());
            opciones.AllowAdmin = true; // para SCAN de claves en la asercion
            _mux = await ConnectionMultiplexer.ConnectAsync(opciones);
            _db = _mux.GetDatabase();
            _registro = new RegistroConcesionValkey(_db, Llaves.KIndex, Llaves.KSeal, PREFIJO);
        }

        public async Task DisposeAsync()
        {
            if (_mux != null) await _mux.DisposeAsync();
            await _c.DisposeAsync();
        }

        [Fact]
        public void Guarda_y_resuelve()
        {
            string token = "tok-" + Guid.NewGuid();
            _registro.Guardar(Llaves.Concesion("ana@empresa-a", TimeSpan.FromMinutes(10)), token, TimeSpan.FromMinutes(10));

            Concesion? c = _registro.Resolver(token);
            Assert.NotNull(c);
            Assert.Equal("ana@empresa-a", c!.UsuarioFinal);
        }

        [Fact]
        public void La_clave_es_hmac_no_el_token_y_nada_en_claro()
        {
            string token = "tok-" + Guid.NewGuid();
            _registro.Guardar(Llaves.Concesion("bruno@empresa-a", TimeSpan.FromMinutes(10)), token, TimeSpan.FromMinutes(10));

            var server = _mux.GetServer(_mux.GetEndPoints()[0]);
            var claves = server.Keys(pattern: PREFIJO + "*").Select(k => (string)k!).ToList();
            Assert.DoesNotContain(PREFIJO + token, claves);
            Assert.Contains(claves, k => k.Length == PREFIJO.Length + 64); // clave = HMAC hex(64)

            // el valor almacenado esta cifrado: no contiene el usuario en claro
            string hmacHex = GoSym1.ToHex(GoSym1.BlindIndex(Llaves.KIndex, Encoding.UTF8.GetBytes(token)));
            byte[] raw = (byte[])_db.StringGet(Encoding.UTF8.GetBytes(PREFIJO + hmacHex))!;
            Assert.DoesNotContain("bruno@empresa-a", Encoding.Latin1.GetString(raw));
        }

        [Fact]
        public void Expira_por_ttl()
        {
            string token = "tok-" + Guid.NewGuid();
            _registro.Guardar(Llaves.Concesion("ana", TimeSpan.FromSeconds(1)), token, TimeSpan.FromSeconds(1));
            Assert.NotNull(_registro.Resolver(token));
            Thread.Sleep(1500);
            Assert.Null(_registro.Resolver(token)); // Valkey purga por TTL (fail-closed)
        }

        [Fact]
        public void Revocar_elimina()
        {
            string token = "tok-" + Guid.NewGuid();
            _registro.Guardar(Llaves.Concesion("ana", TimeSpan.FromMinutes(10)), token, TimeSpan.FromMinutes(10));
            _registro.Revocar(token);
            Assert.Null(_registro.Resolver(token));
        }

        /// <summary>GO-13: la concesion que guardo Java se resuelve en .NET, con la misma clave y datos.</summary>
        [Fact]
        public void Resuelve_la_concesion_que_guardo_Java()
        {
            string archivo = Path.GetFullPath(Path.Combine(AppContext.BaseDirectory, "../../../../vectors/concesion-valkey-1-vectors.json"));
            JsonNode v = JsonNode.Parse(File.ReadAllText(archivo))!;
            JsonNode n = v["concesion"]!;
            string token = (string)v["token"]!;
            byte[] clave = Encoding.UTF8.GetBytes((string)v["clave_esperada"]!);
            var esperada = new Concesion((string)n["id"]!, (string)n["empresa"]!, (string)n["rol"]!, (string)n["usuario"]!,
                DateTimeOffset.FromUnixTimeMilliseconds((long)n["emitida_ms"]!),
                DateTimeOffset.FromUnixTimeMilliseconds((long)n["expira_ms"]!));

            if ((string)v["valor_dotnet_hex"]! == "GENERAR")
            {
                _registro.Guardar(esperada, token, TimeSpan.FromMinutes(1));
                v["valor_dotnet_hex"] = GoSym1.ToHex((byte[])_db.StringGet(clave)!);
                File.WriteAllText(archivo, v.ToJsonString(new JsonSerializerOptions
                {
                    WriteIndented = true,
                    Encoder = System.Text.Encodings.Web.JavaScriptEncoder.UnsafeRelaxedJsonEscaping
                }).ReplaceLineEndings("\n") + "\n");
            }
            foreach (string de in new[] { "valor_java_hex", "valor_dotnet_hex" })
            {
                _db.StringSet(clave, GoSym1.FromHex((string)v[de]!));
                Assert.Equal(esperada, _registro.Resolver(token));
            }
        }
    }

    /// <summary>T1 - Revocacion efectiva contra Valkey real: kill switch con propagacion &lt; 5 s (GO-18).</summary>
    public sealed class RevocacionValkeyE2E : IAsyncLifetime
    {
        private readonly RedisContainer _c = new RedisBuilder().WithImage("valkey/valkey:8.1-alpine").Build();
        private ConnectionMultiplexer _mux = default!;
        private RegistroConcesionValkey _registro = default!;
        private ListaRevocacionValkey _revocaciones = default!;

        public async Task InitializeAsync()
        {
            await _c.StartAsync();
            _mux = await ConnectionMultiplexer.ConnectAsync(_c.GetConnectionString());
            var db = _mux.GetDatabase();
            _registro = new RegistroConcesionValkey(db, Llaves.KIndex, Llaves.KSeal, "go:concesion:");
            _revocaciones = new ListaRevocacionValkey(db, "go:revoc:");
        }

        public async Task DisposeAsync()
        {
            if (_mux != null) await _mux.DisposeAsync();
            await _c.DisposeAsync();
        }

        [Fact]
        public void Revocar_usuario_propaga_y_deniega_en_menos_de_5s()
        {
            var proceso = new ProcesoConcesion(_registro, _revocaciones);
            ResultadoEmision r = proceso.Emitir("empresa-a", "lectura", "ana@empresa-a", TimeSpan.FromMinutes(30));
            Assert.NotNull(proceso.Resolver(r.TokenOpaco));

            var t0 = System.Diagnostics.Stopwatch.StartNew();
            new RevocarAcceso(_revocaciones).RevocarUsuario("empresa-a", "ana@empresa-a");
            bool denegada = proceso.Resolver(r.TokenOpaco) is null;
            t0.Stop();

            Assert.True(denegada, "revocacion efectiva (fail-closed)");
            Assert.True(t0.ElapsedMilliseconds < 5000, $"propagacion < 5 s (fue {t0.ElapsedMilliseconds} ms)");
        }

        [Fact]
        public void Revocar_empresa_corta_a_todos()
        {
            var proceso = new ProcesoConcesion(_registro, _revocaciones);
            ResultadoEmision c = proceso.Emitir("empresa-b", "lectura", "carla", TimeSpan.FromMinutes(30));
            ResultadoEmision d = proceso.Emitir("empresa-b", "lectura", "diego", TimeSpan.FromMinutes(30));
            Assert.NotNull(proceso.Resolver(c.TokenOpaco));

            new RevocarAcceso(_revocaciones).RevocarEmpresa("empresa-b");

            Assert.Null(proceso.Resolver(c.TokenOpaco));
            Assert.Null(proceso.Resolver(d.TokenOpaco));
        }

        [Fact]
        public void El_corte_es_monotono()
        {
            var t = DateTimeOffset.Parse("2027-01-01T00:00:00Z").ToUniversalTime();
            _revocaciones.RevocarUsuario("empresa-c", "eva", t);
            _revocaciones.RevocarUsuario("empresa-c", "eva", t.AddSeconds(-3600)); // mas antiguo: no baja
            Assert.Equal(t, _revocaciones.RevocadoUsuario("empresa-c", "eva"));
        }
    }
}
