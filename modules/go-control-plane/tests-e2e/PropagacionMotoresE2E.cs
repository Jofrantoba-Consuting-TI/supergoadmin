using System;
using System.Data.Common;
using System.Threading.Tasks;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Microsoft.Data.SqlClient;
using MySqlConnector;
using Npgsql;
using Oracle.ManagedDataAccess.Client;
using Testcontainers.MsSql;
using Testcontainers.MySql;
using Testcontainers.Oracle;
using Testcontainers.PostgreSql;
using Xunit;

// Los contenedores comparten recursos (Docker); corre las clases E2E en serie, no en paralelo.
[assembly: CollectionBehavior(DisableTestParallelization = true)]

namespace Jofrantoba.Go.ControlPlane.E2E
{
    internal static class Fixtura
    {
        public static Concesion Concesion(string usuarioFinal)
        {
            var ahora = DateTimeOffset.UtcNow;
            return new Concesion("c-1", "empresa-a", "lectura", usuarioFinal, ahora, ahora.AddSeconds(900));
        }

        public static string? Escalar(DbConnection cx, string sql)
        {
            using DbCommand cmd = cx.CreateCommand();
            cmd.CommandText = sql; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo de la prueba
            object? v = cmd.ExecuteScalar();
            return v is null or DBNull ? null : v.ToString();
        }
    }

    /// <summary>E2E real PostgreSQL: identidad al GUC go.usuario_final, leida con current_setting.</summary>
    public sealed class PostgresE2E : IAsyncLifetime
    {
        private readonly PostgreSqlContainer _c = new PostgreSqlBuilder().Build();
        public Task InitializeAsync() => _c.StartAsync();
        public Task DisposeAsync() => _c.DisposeAsync().AsTask();

        [Fact]
        public void Propaga_identidad_y_se_lee_por_current_setting()
        {
            using var cx = new NpgsqlConnection(_c.GetConnectionString());
            cx.Open();
            var prop = new PropagadorIdentidadPostgres();

            prop.Aplicar(cx, Fixtura.Concesion("ana@empresa-a"));
            Assert.Equal("ana@empresa-a", Fixtura.Escalar(cx, "SELECT current_setting('go.usuario_final', true)"));

            prop.Revertir(cx);
            string? despues = Fixtura.Escalar(cx, "SELECT current_setting('go.usuario_final', true)");
            Assert.True(string.IsNullOrEmpty(despues), "revertir limpia el GUC");
        }
    }

    /// <summary>E2E real MySQL: identidad a la variable de sesion @go_usuario_final.</summary>
    public sealed class MysqlE2E : IAsyncLifetime
    {
        private readonly MySqlContainer _c = new MySqlBuilder().Build();
        public Task InitializeAsync() => _c.StartAsync();
        public Task DisposeAsync() => _c.DisposeAsync().AsTask();

        [Fact]
        public void Propaga_identidad_y_se_lee_por_variable_de_sesion()
        {
            // AllowUserVariables permite distinguir @go_usuario_final (variable) de @val (parametro).
            var cs = new MySqlConnectionStringBuilder(_c.GetConnectionString()) { AllowUserVariables = true };
            using var cx = new MySqlConnection(cs.ConnectionString);
            cx.Open();
            var prop = new PropagadorIdentidadMysql();

            prop.Aplicar(cx, Fixtura.Concesion("ana@empresa-a"));
            Assert.Equal("ana@empresa-a", Fixtura.Escalar(cx, "SELECT @go_usuario_final"));

            prop.Revertir(cx);
            Assert.True(string.IsNullOrEmpty(Fixtura.Escalar(cx, "SELECT @go_usuario_final")), "revertir limpia la variable");
        }
    }

    /// <summary>E2E real SQL Server: identidad a SESSION_CONTEXT via sp_set_session_context.</summary>
    public sealed class SqlServerE2E : IAsyncLifetime
    {
        private readonly MsSqlContainer _c = new MsSqlBuilder().Build();
        public Task InitializeAsync() => _c.StartAsync();
        public Task DisposeAsync() => _c.DisposeAsync().AsTask();

        [Fact]
        public void Propaga_identidad_y_se_lee_por_session_context()
        {
            using var cx = new SqlConnection(_c.GetConnectionString());
            cx.Open();
            var prop = new PropagadorIdentidadSqlServer();

            prop.Aplicar(cx, Fixtura.Concesion("ana@empresa-a"));
            Assert.Equal("ana@empresa-a",
                Fixtura.Escalar(cx, "SELECT CAST(SESSION_CONTEXT(N'go_usuario_final') AS NVARCHAR(128))"));

            prop.Revertir(cx);
            Assert.True(string.IsNullOrEmpty(
                Fixtura.Escalar(cx, "SELECT CAST(SESSION_CONTEXT(N'go_usuario_final') AS NVARCHAR(128))")),
                "revertir limpia el contexto");
        }
    }

    /// <summary>E2E real Oracle: identidad al client identifier via DBMS_SESSION, leida con SYS_CONTEXT.</summary>
    public sealed class OracleE2E : IAsyncLifetime
    {
        private readonly OracleContainer _c = new OracleBuilder().Build();
        public Task InitializeAsync() => _c.StartAsync();
        public Task DisposeAsync() => _c.DisposeAsync().AsTask();

        [Fact]
        public void Propaga_identidad_y_se_lee_por_sys_context()
        {
            using var cx = new OracleConnection(_c.GetConnectionString());
            cx.Open();
            var prop = new PropagadorIdentidadOracle();

            prop.Aplicar(cx, Fixtura.Concesion("ana@empresa-a"));
            Assert.Equal("ana@empresa-a",
                Fixtura.Escalar(cx, "SELECT SYS_CONTEXT('USERENV','CLIENT_IDENTIFIER') FROM DUAL"));

            prop.Revertir(cx);
            Assert.True(string.IsNullOrEmpty(
                Fixtura.Escalar(cx, "SELECT SYS_CONTEXT('USERENV','CLIENT_IDENTIFIER') FROM DUAL")),
                "revertir limpia el client identifier");
        }
    }
}
