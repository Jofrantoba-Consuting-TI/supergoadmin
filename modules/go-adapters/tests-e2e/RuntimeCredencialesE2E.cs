using System;
using System.Data.Common;
using System.Threading.Tasks;
using Jofrantoba.Go.Adapters.Runtime;
using Jofrantoba.Go.Contracts.Dto;
using Microsoft.Data.SqlClient;
using MySqlConnector;
using Npgsql;
using Oracle.ManagedDataAccess.Client;
using Testcontainers.MsSql;
using Testcontainers.MySql;
using Testcontainers.Oracle;
using Testcontainers.PostgreSql;
using Xunit;

namespace Jofrantoba.Go.Adapters.E2E
{
    /// <summary>
    /// P0-04 perfil <i>runtime-owned</i> en .NET, paridad con los E2E de Java: el runtime genera la contraseña, el motor
    /// solo guarda el verificador (no la clave en claro), conviven dos generaciones y la revocación borra la credencial.
    /// PostgreSQL, MySQL y SQL Server se certifican aquí; Oracle queda para el equipo de 32 GB (variable GO_ORACLE_E2E=1).
    /// </summary>
    public sealed class RuntimeCredencialesE2E
    {
        private const string Clave = "Strong!Passw0rd";

        [Fact]
        public async Task Postgres()
        {
            await using var c = new PostgreSqlBuilder().WithImage("postgres:16-alpine").Build();
            await c.StartAsync();
            string adminCs = new NpgsqlConnectionStringBuilder(c.GetConnectionString()) { Pooling = false }.ConnectionString;
            using (var a = new NpgsqlConnection(adminCs))
            {
                a.Open();
                Ejecutar(a, "CREATE ROLE rol_app_lectura NOLOGIN");
                Ejecutar(a, "CREATE TABLE t (x int)");
                Ejecutar(a, "INSERT INTO t VALUES (1)");
                Ejecutar(a, "GRANT SELECT ON t TO rol_app_lectura");
            }
            Func<DbConnection> admin = () => new NpgsqlConnection(adminCs);
            var d = new Descriptor("d", "empresa-a", "lectura", "POSTGRESQL", c.Hostname, c.GetMappedPublicPort(5432),
                "postgres", "SET_ROLE", "rol_app_lectura");

            var prov = new ProveedorCredencialRuntimePostgres(admin, TimeSpan.FromMinutes(15), 5);
            CredencialEfimera cred = prov.Obtener(d);
            string clave = new string(cred.Secreto);
            Assert.Matches("^go_rt_[a-z0-9]{16}$", cred.Usuario);
            Assert.Equal(cred.Usuario, cred.LeaseId);

            string userCs = new NpgsqlConnectionStringBuilder(adminCs)
                { Username = cred.Usuario, Password = clave, Pooling = false }.ConnectionString;
            using (var u = new NpgsqlConnection(userCs))
            {
                u.Open();
                Assert.Equal(1, Convert.ToInt32(Escalar(u, "SELECT x FROM t")));
            }
            string hash = (string)Escalar(admin(), "SELECT rolpassword FROM pg_authid WHERE rolname = '" + cred.Usuario + "'", abrir: true)!;
            Assert.StartsWith("SCRAM-SHA-256$", hash);
            Assert.DoesNotContain(clave, hash);

            // convivencia de dos generaciones
            CredencialEfimera v2 = prov.Obtener(d);
            Assert.NotEqual(cred.Usuario, v2.Usuario);

            // revocación + idempotencia + conexión rechazada
            var rev = new RevocadorCredencialRuntimePostgres(admin);
            rev.Revocar(cred.LeaseId);
            Assert.ThrowsAny<NpgsqlException>(() => { using var x = new NpgsqlConnection(userCs); x.Open(); });
            rev.Revocar(cred.LeaseId); // idempotente
            rev.Revocar(v2.LeaseId);
            Assert.Throws<CredencialRuntimeException>(() => rev.Revocar("postgres"));
            cred.Limpiar(); v2.Limpiar();
        }

        [Fact]
        public async Task Mysql()
        {
            await using var c = new MySqlBuilder().WithImage("mysql:8.0").WithUsername("root").WithPassword(Clave).Build();
            await c.StartAsync();
            string adminCs = new MySqlConnectionStringBuilder(c.GetConnectionString())
                { Database = "", AllowPublicKeyRetrieval = true, SslMode = MySqlSslMode.None, Pooling = false }.ConnectionString;
            using (var a = new MySqlConnection(adminCs))
            {
                a.Open();
                Ejecutar(a, "CREATE DATABASE IF NOT EXISTS testdb");
                Ejecutar(a, "CREATE ROLE 'rol_app_lectura'");
                Ejecutar(a, "CREATE TABLE testdb.t (x int)");
                Ejecutar(a, "INSERT INTO testdb.t VALUES (1)");
                Ejecutar(a, "GRANT SELECT ON testdb.t TO 'rol_app_lectura'");
            }
            Func<DbConnection> admin = () => new MySqlConnection(adminCs);
            var d = new Descriptor("d", "empresa-a", "lectura", "MYSQL", c.Hostname, c.GetMappedPublicPort(3306),
                "testdb", "SET_ROLE", "rol_app_lectura");

            var prov = new ProveedorCredencialRuntimeMysql(admin, TimeSpan.FromMinutes(15), 5);
            CredencialEfimera cred = prov.Obtener(d);
            string clave = new string(cred.Secreto);
            Assert.Matches("^go_rt_[a-z0-9]{16}$", cred.Usuario);

            string userCs = new MySqlConnectionStringBuilder(adminCs)
                { Database = "testdb", UserID = cred.Usuario, Password = clave }.ConnectionString;
            using (var u = new MySqlConnection(userCs))
            {
                u.Open();
                Assert.Equal(1, Convert.ToInt32(Escalar(u, "SELECT x FROM t")));
            }
            string auth = (string)Escalar(admin(), "SELECT authentication_string FROM mysql.user WHERE user = '" + cred.Usuario + "'", abrir: true)!;
            Assert.StartsWith("$A$", auth);
            Assert.DoesNotContain(clave, auth);

            CredencialEfimera v2 = prov.Obtener(d);
            Assert.NotEqual(cred.Usuario, v2.Usuario);

            var rev = new RevocadorCredencialRuntimeMysql(admin);
            rev.Revocar(cred.LeaseId);
            Assert.ThrowsAny<MySqlException>(() => { using var x = new MySqlConnection(userCs); x.Open(); });
            rev.Revocar(cred.LeaseId); // idempotente
            rev.Revocar(v2.LeaseId);
            Assert.Throws<CredencialRuntimeException>(() => rev.Revocar("root"));
            cred.Limpiar(); v2.Limpiar();
        }

        [Fact]
        public async Task SqlServer()
        {
            await using var c = new MsSqlBuilder().WithImage("mcr.microsoft.com/mssql/server:2022-CU14-ubuntu-22.04").Build();
            await c.StartAsync();
            string adminCs = new SqlConnectionStringBuilder(c.GetConnectionString()) { Pooling = false, TrustServerCertificate = true }.ConnectionString;
            using (var a = new SqlConnection(adminCs))
            {
                a.Open();
                Ejecutar(a, "IF DB_ID('testdb') IS NULL CREATE DATABASE testdb");
                a.ChangeDatabase("testdb");
                Ejecutar(a, "CREATE ROLE rol_app_lectura");
                Ejecutar(a, "CREATE TABLE t (x int)");
                Ejecutar(a, "INSERT INTO t VALUES (1)");
                Ejecutar(a, "GRANT SELECT ON OBJECT::t TO rol_app_lectura");
            }
            Func<DbConnection> admin = () => new SqlConnection(adminCs);
            var d = new Descriptor("d", "empresa-a", "lectura", "SQLSERVER", c.Hostname, c.GetMappedPublicPort(1433),
                "testdb", "SET_ROLE", "rol_app_lectura");

            var prov = new ProveedorCredencialRuntimeSqlServer(admin, TimeSpan.FromMinutes(15));
            CredencialEfimera cred = prov.Obtener(d);
            string clave = new string(cred.Secreto);
            Assert.Matches("^go_rt_[a-z0-9]{16}$", cred.Usuario);
            Assert.StartsWith("testdb", cred.LeaseId);

            string userCs = new SqlConnectionStringBuilder(adminCs)
                { InitialCatalog = "testdb", UserID = cred.Usuario, Password = clave, IntegratedSecurity = false }.ConnectionString;
            using (var u = new SqlConnection(userCs))
            {
                u.Open();
                Assert.Equal(1, Convert.ToInt32(Escalar(u, "SELECT x FROM t")));
            }
            byte[] hash = (byte[])Escalar(admin(), "SELECT password_hash FROM sys.sql_logins WHERE name = '" + cred.Usuario + "'", abrir: true)!;
            Assert.True(hash.Length >= 2 && hash[0] == 0x02 && hash[1] == 0x00);

            CredencialEfimera v2 = prov.Obtener(d);
            Assert.NotEqual(cred.Usuario, v2.Usuario);

            var rev = new RevocadorCredencialRuntimeSqlServer(admin);
            rev.Revocar(cred.LeaseId);
            Assert.ThrowsAny<SqlException>(() => { using var x = new SqlConnection(userCs); x.Open(); });
            rev.Revocar(cred.LeaseId); // idempotente
            rev.Revocar(v2.LeaseId);
            Assert.Throws<CredencialRuntimeException>(() => rev.Revocar("testdb\u001fsa"));
            cred.Limpiar(); v2.Limpiar();
        }

        [Fact]
        public async Task Oracle()
        {
            // Pendiente de certificar en el equipo de 32 GB: contenedor pesado + verificador 12c a validar.
            if (Environment.GetEnvironmentVariable("GO_ORACLE_E2E") != "1")
            {
                return;
            }
            await using var c = new OracleBuilder().WithImage("gvenzl/oracle-xe:21.3.0-slim-faststart").WithPassword(Clave).Build();
            await c.StartAsync();
            // El usuario por defecto de Testcontainers es la cuenta de aplicación (sin CREATE ROLE): el admin es SYSTEM, como en Java.
            string adminCs = new OracleConnectionStringBuilder(c.GetConnectionString()) { UserID = "system", Password = Clave, Pooling = false }.ConnectionString;
            using (var a = new OracleConnection(adminCs))
            {
                a.Open();
                Ejecutar(a, "CREATE ROLE rol_app_lectura");
                Ejecutar(a, "CREATE TABLE t (x number)");
                Ejecutar(a, "INSERT INTO t VALUES (1)");
                Ejecutar(a, "GRANT SELECT ON t TO rol_app_lectura");
            }
            Func<DbConnection> admin = () => new OracleConnection(adminCs);
            var d = new Descriptor("d", "empresa-a", "lectura", "ORACLE", c.Hostname, c.GetMappedPublicPort(1521),
                "XEPDB1", "SET_ROLE", "rol_app_lectura");

            var prov = new ProveedorCredencialRuntimeOracle(admin, TimeSpan.FromMinutes(15));
            CredencialEfimera cred = prov.Obtener(d);
            string clave = new string(cred.Secreto);
            Assert.Matches("^GO_RT_[A-Z0-9]{16}$", cred.Usuario);

            string userCs = new OracleConnectionStringBuilder(adminCs) { UserID = cred.Usuario, Password = clave }.ConnectionString;
            using (var u = new OracleConnection(userCs))
            {
                u.Open();
                Assert.Equal(1, Convert.ToInt32(Escalar(u, "SELECT x FROM system.t")));
            }
            var rev = new RevocadorCredencialRuntimeOracle(admin);
            rev.Revocar(cred.LeaseId);
            rev.Revocar(cred.LeaseId); // idempotente
            Assert.Throws<CredencialRuntimeException>(() => rev.Revocar("SYSTEM"));
            cred.Limpiar();
        }

        private static void Ejecutar(DbConnection c, string sql)
        {
            using DbCommand cmd = c.CreateCommand();
            cmd.CommandText = sql; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo de la prueba
            cmd.ExecuteNonQuery();
        }

        private static object? Escalar(DbConnection c, string sql, bool abrir = false)
        {
            if (abrir) c.Open();
            try
            {
                using DbCommand cmd = c.CreateCommand();
                cmd.CommandText = sql; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo de la prueba
                return cmd.ExecuteScalar();
            }
            finally
            {
                if (abrir) c.Dispose();
            }
        }
    }
}
