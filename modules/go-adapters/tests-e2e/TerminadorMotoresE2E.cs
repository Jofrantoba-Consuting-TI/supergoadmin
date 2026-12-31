using System;
using System.Data.Common;
using System.Threading.Tasks;
using Jofrantoba.Go.Adapters.Rotacion;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Adapters.Transporte;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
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
    /// <summary>Corte de sesiones en cada motor real. Paridad con TerminadorSesionesMotoresTest de Java.</summary>
    public sealed class TerminadorMotoresE2E
    {
        private const string Clave = "Clave_Lab_2026";

        [Fact]
        public async Task Postgresql()
        {
            await using PostgreSqlContainer c = new PostgreSqlBuilder().WithImage("postgres:16-alpine").Build();
            await c.StartAsync();
            Func<string?, string?, DbConnection> abrir = (u, p) =>
            {
                var b = new NpgsqlConnectionStringBuilder(c.GetConnectionString()) { Pooling = false };
                if (u != null) { b.Username = u; b.Password = p; }
                return new NpgsqlConnection(b.ConnectionString);
            };
            Verificar("POSTGRESQL", abrir, "v-app-1", "v-app-2", "CREATE ROLE \"{0}\" LOGIN PASSWORD '" + Clave + "'");

            using DbConnection admin = Abierta(abrir(null, null));
            Ejecutar(admin, $"CREATE ROLE \"v-app-3\" LOGIN PASSWORD '{Clave}'");
            using DbConnection huerfana = Abierta(abrir("v-app-3", Clave));
            Ejecutar(admin, "DROP ROLE \"v-app-3\"");
            Ejecutar(huerfana, "select 1"); // la sesion sobrevive a su usuario
            huerfana.Close();
            SoloCortaSusHuerfanas("POSTGRESQL", abrir, cs => new NpgsqlConnection(cs), c.GetMappedPublicPort(5432), "postgres",
                $"CREATE ROLE \"v-app-4\" LOGIN PASSWORD '{Clave}'", "DROP ROLE \"v-app-4\"");
        }

        [Fact]
        public async Task Mysql()
        {
            await using MySqlContainer c = new MySqlBuilder().WithImage("mysql:8.0").WithUsername("root").WithPassword(Clave).Build();
            await c.StartAsync();
            Func<string?, string?, DbConnection> abrir = (u, p) =>
            {
                var b = new MySqlConnectionStringBuilder(c.GetConnectionString()) { Pooling = false, Database = "", AllowPublicKeyRetrieval = true };
                if (u != null) { b.UserID = u; b.Password = p; }
                return new MySqlConnection(b.ConnectionString);
            };
            SoloCortaSusHuerfanas("MYSQL", abrir, cs => new MySqlConnection(cs + ";AllowPublicKeyRetrieval=true"),
                c.GetMappedPublicPort(3306), "", $"CREATE USER 'v-app-4'@'%' IDENTIFIED BY '{Clave}'", "DROP USER 'v-app-4'@'%'");
            Verificar("MYSQL", abrir, "v-app-1", "v-app-2", "CREATE USER '{0}'@'%' IDENTIFIED BY '" + Clave + "'");
        }

        [Fact]
        public async Task Sqlserver()
        {
            await using MsSqlContainer c = new MsSqlBuilder().WithImage("mcr.microsoft.com/mssql/server:2022-CU14-ubuntu-22.04").Build();
            await c.StartAsync();
            Verificar("SQLSERVER", (u, p) =>
            {
                var b = new SqlConnectionStringBuilder(c.GetConnectionString()) { Pooling = false, ConnectRetryCount = 0 };
                if (u != null) { b.UserID = u; b.Password = p; }
                return new SqlConnection(b.ConnectionString);
            }, "v-app-1", "v-app-2", "CREATE LOGIN [{0}] WITH PASSWORD = '" + Clave + "'");
        }

        [Fact]
        public async Task Oracle()
        {
            await using OracleContainer c = new OracleBuilder().WithImage("gvenzl/oracle-xe:21.3.0-slim-faststart").WithPassword(Clave).Build();
            await c.StartAsync();
            Verificar("ORACLE", (u, p) => new OracleConnection(new OracleConnectionStringBuilder(c.GetConnectionString())
            {
                Pooling = false, UserID = u ?? "system", Password = p ?? Clave,
            }.ConnectionString), "V_APP_1", "V_APP_2",
                "CREATE USER \"{0}\" IDENTIFIED BY \"" + Clave + "\"", "GRANT CREATE SESSION TO \"{0}\"");
        }

        private sealed class Fijo : IRepositorioDescriptor, IProveedorCredencial
        {
            private readonly Descriptor _d;
            public Fijo(Descriptor d) { _d = d; }
            public Descriptor? Buscar(string e, string r) => _d;
            public CredencialEfimera Obtener(Descriptor d) => new("v-app-4", Clave.ToCharArray(), "", DateTimeOffset.UtcNow.AddHours(1));
        }

        /// <summary>Dos sesiones de un usuario borrado: una es del pool, abierta por el pool real, y la otra no tiene que ver con GO.</summary>
        private static void SoloCortaSusHuerfanas(string motor, Func<string?, string?, DbConnection> abrir,
            Func<string, DbConnection> crear, int puerto, string bd, string alta, string baja)
        {
            var d = new Descriptor("d", "e", "r", motor, "127.0.0.1", puerto, bd, "SET_ROLE", "x");
            using DbConnection a = Abierta(abrir(null, null));
            Ejecutar(a, alta);
            var fijo = new Fijo(d);
            using var pool = new FuenteDatosMultiTenantPool(fijo, fijo,
                motor == "MYSQL" ? new PropagadorIdentidadMysql() : new PropagadorIdentidadPostgres(), 1,
                BordeBd.Abridor((_, cs) => crear(cs + ";Pooling=false"), ModoTransporte.Plano, null));
            using DbConnection propia = pool.GetConnection(
                new Concesion("c", "e", "r", "ana", DateTimeOffset.UtcNow, DateTimeOffset.UtcNow.AddMinutes(15)));
            using DbConnection ajena = Abierta(abrir("v-app-4", Clave));
            Ejecutar(a, baja);
            int n = new TerminadorSesionesAdoNet(_ => Abierta(abrir(null, null))).TerminarHuerfanas(d);
            Console.WriteLine($"[GO-HUERFANAS] {motor}: terminadas {n} de 2 sesiones huerfanas (1 es de GO)");
            Ejecutar(ajena, "select 1");
            Assert.ThrowsAny<Exception>(() => Ejecutar(propia, "select 1"));
            Assert.Equal(1, n);
        }

        private static void Verificar(string motor, Func<string?, string?, DbConnection> abrir, string u, string otro, params string[] alta)
        {
            Descriptor d = D(motor);
            var t = new TerminadorSesionesAdoNet(_ => Abierta(abrir(null, null)));
            using (DbConnection a = Abierta(abrir(null, null)))
            {
                foreach (string usuario in new[] { u, otro })
                {
                    foreach (string sql in alta) Ejecutar(a, string.Format(sql, usuario));
                }
            }
            string ping = motor == "ORACLE" ? "select 1 from dual" : "select 1";
            using DbConnection s1 = Abierta(abrir(u, Clave));
            using DbConnection s2 = Abierta(abrir(u, Clave));
            using DbConnection ajena = Abierta(abrir(otro, Clave));
            Assert.Equal(2, t.Contar(d, u));
            Assert.Equal(2, t.ContarPosibles(d, u));
            if (motor != "POSTGRESQL") // sin permiso para ver las ajenas debe fallar, no decir cero
            {
                var sinPermiso = new TerminadorSesionesAdoNet(_ => Abierta(abrir(otro, Clave)));
                Assert.ThrowsAny<Exception>(() => sinPermiso.ContarPosibles(d, u));
            }
            Assert.Equal(0, t.Terminar(d, u));
            Assert.Equal(0, t.Contar(d, u));
            Assert.ThrowsAny<Exception>(() => Ejecutar(s1, ping));
            Assert.ThrowsAny<Exception>(() => Ejecutar(s2, ping));
            Assert.ThrowsAny<Exception>(() => Abierta(abrir(u, Clave))); // no puede volver a entrar
            Ejecutar(ajena, ping);                                      // otro usuario no se ve afectado
            Assert.Equal(1, t.Contar(d, otro));
            Assert.Equal(0, t.Terminar(d, "NO_EXISTE"));
            Assert.Equal(0, t.TerminarHuerfanas(d));
            Assert.Throws<ArgumentException>(() => t.Terminar(d, "x\"; DROP ROLE y"));
        }

        private static Descriptor D(string motor) => new("d", "e", "r", motor, "h", 1, "bd", "SET_ROLE", "x");

        private static DbConnection Abierta(DbConnection c) { c.Open(); return c; }

        private static void Ejecutar(DbConnection c, string sql)
        {
            using DbCommand cmd = c.CreateCommand();
            cmd.CommandText = sql; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo de la prueba
            cmd.ExecuteNonQuery();
        }
    }
}
