using System;
using System.Collections.Generic;
using System.Net.Http;
using System.Text;
using System.Text.Json;
using System.Threading.Tasks;
using DotNet.Testcontainers.Builders;
using DotNet.Testcontainers.Containers;
using DotNet.Testcontainers.Networks;
using Jofrantoba.Go.Adapters.OpenBao;
using Jofrantoba.Go.Contracts.Dto;
using Npgsql;
using Testcontainers.PostgreSql;
using Xunit;

namespace Jofrantoba.Go.Adapters.E2E
{
    /// <summary>
    /// Integracion del adaptador OpenBao contra OpenBao + PostgreSQL reales (Testcontainers),
    /// replicando la configuracion de SPK-02: motor database + rol + credenciales dinamicas.
    /// </summary>
    public sealed class ProveedorCredencialOpenBaoE2E : IAsyncLifetime
    {
        private const string TOKEN = "root";
        private static readonly HttpClient Http = new();

        private readonly INetwork _net = new NetworkBuilder().Build();
        private PostgreSqlContainer _pg = default!;
        private IContainer _bao = default!;
        private string _baseUrl = default!;
        private ProveedorCredencialOpenBao _proveedor = default!;

        private static readonly Descriptor DESCRIPTOR = new(
            "desc-1", "empresa-a", "lectura", "POSTGRESQL",
            "pg-lab", 5432, "appdb", "SET_ROLE", "openbao:database/creds/rol-empresa-a");

        private const string InitSql = @"
            CREATE ROLE rol_app_lectura NOLOGIN;
            CREATE TABLE IF NOT EXISTS t_demo (id INT PRIMARY KEY, dato TEXT);
            INSERT INTO t_demo VALUES (1, 'uno') ON CONFLICT DO NOTHING;
            GRANT USAGE ON SCHEMA public TO rol_app_lectura;
            GRANT SELECT ON t_demo TO rol_app_lectura;";

        public async Task InitializeAsync()
        {
            await _net.CreateAsync();

            _pg = new PostgreSqlBuilder()
                .WithImage("postgres:16-alpine")
                .WithNetwork(_net).WithNetworkAliases("pg-lab")
                .WithDatabase("appdb").WithUsername("postgres").WithPassword("postgres")
                .Build();
            await _pg.StartAsync();

            await using (var cx = new NpgsqlConnection(_pg.GetConnectionString()))
            {
                await cx.OpenAsync();
                await using var cmd = cx.CreateCommand();
                cmd.CommandText = InitSql; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo de la prueba
                await cmd.ExecuteNonQueryAsync();
            }

            _bao = new ContainerBuilder()
                .WithImage("openbao/openbao:2.2.0")
                .WithNetwork(_net).WithNetworkAliases("openbao")
                .WithEnvironment("BAO_DEV_ROOT_TOKEN_ID", TOKEN)
                .WithCommand("server", "-dev", "-dev-listen-address=0.0.0.0:8200")
                .WithPortBinding(8200, true)
                .WithWaitStrategy(Wait.ForUnixContainer()
                    .UntilHttpRequestIsSucceeded(r => r.ForPath("/v1/sys/health").ForPort(8200)))
                .Build();
            await _bao.StartAsync();

            _baseUrl = $"http://{_bao.Hostname}:{_bao.GetMappedPublicPort(8200)}";
            await ConfigurarMotorDatabase();
            _proveedor = new ProveedorCredencialOpenBao(_baseUrl, TOKEN);
        }

        public async Task DisposeAsync()
        {
            if (_bao != null) await _bao.DisposeAsync();
            if (_pg != null) await _pg.DisposeAsync();
            await _net.DeleteAsync();
        }

        [Fact]
        public void Emite_credencial_dinamica_con_lease()
        {
            CredencialEfimera c = _proveedor.Obtener(DESCRIPTOR);
            Assert.False(string.IsNullOrWhiteSpace(c.Usuario), "usuario dinamico presente");
            Assert.True(c.Secreto.Length > 0, "secreto presente");
            Assert.False(string.IsNullOrWhiteSpace(c.LeaseId), "lease presente");
            Assert.True(c.ExpiraEn > DateTimeOffset.UtcNow, "TTL futuro");
        }

        [Fact]
        public void Cada_llamada_emite_un_usuario_distinto()
        {
            CredencialEfimera a = _proveedor.Obtener(DESCRIPTOR);
            CredencialEfimera b = _proveedor.Obtener(DESCRIPTOR);
            Assert.NotEqual(a.Usuario, b.Usuario); // credenciales efimeras frescas por llamada
        }

        // --- configuracion del motor database, equivalente a run-spk-02.sh ---

        private async Task ConfigurarMotorDatabase()
        {
            await Post("sys/mounts/database", new Dictionary<string, string> { ["type"] = "database" });

            await Post("database/config/pg-lab", new Dictionary<string, string>
            {
                ["plugin_name"] = "postgresql-database-plugin",
                ["allowed_roles"] = "rol-empresa-a",
                ["connection_url"] = "postgresql://{{username}}:{{password}}@pg-lab:5432/appdb?sslmode=disable",
                ["username"] = "postgres",
                ["password"] = "postgres",
            });

            await Post("database/roles/rol-empresa-a", new Dictionary<string, string>
            {
                ["db_name"] = "pg-lab",
                ["creation_statements"] =
                    "CREATE ROLE \"{{name}}\" WITH LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}'; " +
                    "GRANT rol_app_lectura TO \"{{name}}\";",
                ["revocation_statements"] =
                    "REVOKE rol_app_lectura FROM \"{{name}}\"; DROP ROLE IF EXISTS \"{{name}}\";",
                ["default_ttl"] = "15m",
                ["max_ttl"] = "1h",
            });
        }

        private async Task Post(string ruta, Dictionary<string, string> cuerpo)
        {
            using var req = new HttpRequestMessage(HttpMethod.Post, _baseUrl + "/v1/" + ruta)
            {
                Content = new StringContent(JsonSerializer.Serialize(cuerpo), Encoding.UTF8, "application/json"),
            };
            req.Headers.Add("X-Vault-Token", TOKEN);
            using HttpResponseMessage resp = await Http.SendAsync(req);
            if ((int)resp.StatusCode >= 300)
            {
                string body = await resp.Content.ReadAsStringAsync();
                throw new InvalidOperationException($"config {ruta} -> {(int)resp.StatusCode} {body}");
            }
        }
    }
}
