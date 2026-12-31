using System;
using System.Collections.Generic;
using System.Data.Common;
using System.Diagnostics;
using System.Linq;
using System.Threading.Tasks;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Adapters.Transporte;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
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
using Xunit.Abstractions;

namespace Jofrantoba.Go.Adapters.E2E
{
    /// <summary>
    /// Lo que un usuario deja en la sesion no llega al siguiente: transaccion, identidad, rol, tablas
    /// temporales y ajustes. Se comprueba en la <b>misma</b> conexion fisica. Paridad con LimpiezaSesionTest.
    /// </summary>
    public sealed class LimpiezaSesionE2E
    {
        private const string Clave = "Clave_Lab_2026";
        private const string Falla = "(falla)";
        private readonly ITestOutputHelper _salida;

        public LimpiezaSesionE2E(ITestOutputHelper salida) { _salida = salida; }

        [Fact]
        public async Task Postgres()
        {
            await using PostgreSqlContainer c = new PostgreSqlBuilder().WithImage("postgres:16-alpine")
                .WithDatabase("postgres").WithUsername("postgres").WithPassword(Clave).Build();
            await c.StartAsync();
            using DbConnection admin = Admin(new NpgsqlConnection(c.GetConnectionString()),
                "create role app login password '" + Clave + "'", "create role otro", "grant otro to app",
                "create table datos(a int)", "grant all on datos to app, otro");
            Verificar(admin, "POSTGRESQL", c.GetMappedPublicPort(5432), "postgres", cs => new NpgsqlConnection(cs),
                "select pg_backend_pid()", "begin",
                new[]
                {
                    "create temp table t(a int)", "select pg_advisory_lock(7)", "listen canal",
                    "set session characteristics as transaction isolation level serializable",
                    "set search_path to pg_catalog", "set role otro"
                },
                ("select current_user", "app"), ("show search_path", "\"$user\", public"),
                ("show transaction_isolation", "read committed"), ("select count(*) from pg_temp.t", Falla),
                ("select count(*) from pg_locks where locktype = 'advisory'", "0"),
                ("select count(*) from pg_listening_channels()", "0"),
                ("select coalesce(current_setting('go.usuario_final', true), '')", ""));
            Congelada(c.Id, "POSTGRESQL", c.GetMappedPublicPort(5432), "postgres", cs => new NpgsqlConnection(cs));
        }

        [Fact]
        public async Task Mysql()
        {
            await using MySqlContainer c = new MySqlBuilder().WithImage("mysql:8.0").WithUsername("root").WithPassword(Clave).Build();
            await c.StartAsync();
            using DbConnection admin = Admin(new MySqlConnection(new MySqlConnectionStringBuilder(c.GetConnectionString())
                { Database = "", AllowPublicKeyRetrieval = true }.ConnectionString),
                "create database bd", "create table bd.datos(a int)",
                "create user 'app'@'%' identified with mysql_native_password by '" + Clave + "'",
                "grant all on bd.* to 'app'@'%'", "use bd");
            Verificar(admin, "MYSQL", c.GetMappedPublicPort(3306), "bd",
                cs => new MySqlConnection(cs + ";Allow User Variables=true"), "select connection_id()", "start transaction",
                new[]
                {
                    "create temporary table t(a int)", "set @otra = 1", "select get_lock('L', 0)",
                    "set session sql_mode = ''", "set session transaction isolation level serializable"
                },
                ("select @otra", ""), ("select @go_usuario_final", ""), ("select count(*) from t", Falla),
                ("select is_free_lock('L')", "1"), ("select locate('STRICT_TRANS', @@sql_mode) > 0", "1"),
                ("select @@transaction_isolation", "REPEATABLE-READ"));
            Congelada(c.Id, "MYSQL", c.GetMappedPublicPort(3306), "bd", cs => new MySqlConnection(cs));
        }

        [Fact]
        public async Task Sqlserver()
        {
            await using MsSqlContainer c = new MsSqlBuilder().WithImage("mcr.microsoft.com/mssql/server:2022-CU14-ubuntu-22.04").Build();
            await c.StartAsync();
            using DbConnection admin = Admin(new SqlConnection(c.GetConnectionString()),
                "create login app with password = '" + Clave + "'", "create database bd", "use bd",
                "create user app for login app", "create user otro without login", "grant impersonate on user::otro to app",
                "create table datos(a int)", "grant select, insert on datos to app");
            Verificar(admin, "SQLSERVER", c.GetMappedPublicPort(1433), "bd", cs => new SqlConnection(cs), "select @@spid", "begin tran",
                new[]
                {
                    "create table #t(a int)", "create table #con_guion(a int)", "set lock_timeout 77",
                    "set transaction isolation level serializable", "execute as user = 'otro'"
                },
                ("select user_name()", "app"), ("select @@lock_timeout", "-1"), ("select count(*) from #t", Falla),
                ("select count(*) from #con_guion", Falla),
                ("select transaction_isolation_level from sys.dm_exec_sessions where session_id = @@spid", "2"),
                ("select cast(session_context(N'go_usuario_final') as varchar(50))", ""));
        }

        [Fact]
        public async Task Oracle()
        {
            await using OracleContainer c = new OracleBuilder().WithImage("gvenzl/oracle-xe:21.3.0-slim-faststart").WithPassword(Clave).Build();
            await c.StartAsync();
            int puerto = c.GetMappedPublicPort(1521);
            using DbConnection admin = Admin(new OracleConnection($"Data Source=//127.0.0.1:{puerto}/XEPDB1;User Id=system;Password={Clave}"),
                "create user app identified by \"" + Clave + "\" quota unlimited on users", "grant create session to app",
                "create table app.datos(a number)", "create package app.p as v number := 0; end;",
                "create function app.pv return number is begin return p.v; end;", "alter session set current_schema = app");
            Verificar(admin, "ORACLE", puerto, "XEPDB1", cs => new OracleConnection(cs),
                "select sys_context('USERENV', 'SESSIONID') from dual", null,
                new[] { "begin p.v := 5; end;", "alter session set isolation_level = serializable" },
                ("select pv from dual", "0"), ("select sys_context('USERENV', 'CLIENT_IDENTIFIER') from dual", ""));
        }

        /// <summary>Con el usuario "nadie" no se pone identidad: asi se ve la que quedo.</summary>
        private sealed class ConNadie : IPropagadorIdentidad
        {
            private readonly IPropagadorIdentidad _real;
            public ConNadie(IPropagadorIdentidad real) { _real = real; }
            public DbConnection Aplicar(DbConnection cx, Concesion c) => c.UsuarioFinal == "nadie" ? cx : _real.Aplicar(cx, c);
            public bool Limpia { get; set; } = true;
            public void Revertir(DbConnection cx) { if (Limpia) { _real.Revertir(cx); } }
        }

        private sealed class Fijo : IRepositorioDescriptor, IProveedorCredencial
        {
            private readonly Descriptor _d;
            public Fijo(Descriptor d) { _d = d; }
            public Descriptor? Buscar(string empresa, string rol) => _d;
            public CredencialEfimera Obtener(Descriptor d) => new("app", Clave.ToCharArray(), "", DateTimeOffset.UtcNow.AddHours(1));
        }

        private void Verificar(DbConnection admin, string motor, int puerto, string bd, Func<string, DbConnection> crear,
            string id, string? abrirTx, string[] ensuciar, params (string Consulta, string Valor)[] esperado)
        {
            var bdFija = new Fijo(new Descriptor("d", "empresa-a", "lectura", motor, "127.0.0.1", puerto, bd, "SET_ROLE", "x"));
            var propagador = new ConNadie(new PropagadorIdentidadMultimotor().ParaMotor(motor));
            using var fuente = new FuenteDatosMultiTenantPool(bdFija, bdFija, propagador, 1,
                BordeBd.Abridor((_, cs) => crear(cs), ModoTransporte.Plano, null));
            DbConnection Abrir(string usuario) => fuente.GetConnection(new Concesion("c", "empresa-a", "lectura", usuario,
                DateTimeOffset.UtcNow, DateTimeOffset.UtcNow.AddMinutes(1)));

            string fisica;
            using (DbConnection cx = Abrir("ana"))
            {
                fisica = Leer(cx, id);
                foreach (string sql in ensuciar) { Ejecutar(cx, sql); }
            }
            using (DbConnection cx = Abrir("nadie"))
            {
                Assert.Equal(esperado, esperado.Select(e => (e.Consulta, Leer(cx, e.Consulta))).ToArray());
                Assert.Equal(fisica, Leer(cx, id)); // la misma conexion: limpiar no es cerrar
            }

            using (DbConnection cx = Abrir("ana")) // transaccion sin terminar
            {
                DbTransaction tx = cx.BeginTransaction();
                Ejecutar(cx, "insert into datos values (1)", tx);
            }
            using (DbConnection cx = Abrir("nadie"))
            {
                Ejecutar(cx, "insert into datos values (2)");
                Assert.Equal("1", Leer(admin, "select count(*) from datos")); // lo del siguiente se confirma y lo anterior no
            }
            if (abrirTx != null)
            {
                using (DbConnection cx = Abrir("ana")) // la misma, abierta con texto: el driver no la anuncia
                {
                    Ejecutar(cx, abrirTx);
                    Ejecutar(cx, "insert into datos values (3)");
                }
                using (DbConnection cx = Abrir("nadie"))
                {
                    Ejecutar(cx, "insert into datos values (4)");
                    Assert.Equal("2", Leer(admin, "select count(*) from datos"));
                }
            }
            double Medir()
            {
                for (int i = 0; i < 300; i++) { Abrir("ana").Dispose(); } // calentamiento
                var reloj = Stopwatch.StartNew();
                for (int i = 0; i < 1000; i++) { Abrir("ana").Dispose(); }
                return reloj.Elapsed.TotalMilliseconds / 1000;
            }
            double con = Medir();
            propagador.Limpia = false;
            _salida.WriteLine($"{motor}: {con:F2} ms por prestamo y devolucion; sin limpiar, {Medir():F2}");
        }

        /// <summary>Con la BD sin responder, devolver la conexion tarda lo acotado, y al volver se atiende con otra.</summary>
        private void Congelada(string contenedor, string motor, int puerto, string bd, Func<string, DbConnection> crear)
        {
            var bdFija = new Fijo(new Descriptor("d", "empresa-a", "lectura", motor, "127.0.0.1", puerto, bd, "SET_ROLE", "x"));
            using var fuente = new FuenteDatosMultiTenantPool(bdFija, bdFija, new PropagadorIdentidadMultimotor().ParaMotor(motor), 1,
                BordeBd.Abridor((_, cs) => crear(cs), ModoTransporte.Plano, null));
            DbConnection Abrir() => fuente.GetConnection(new Concesion("c", "empresa-a", "lectura", "ana",
                DateTimeOffset.UtcNow, DateTimeOffset.UtcNow.AddMinutes(1)));
            void Docker(string accion)
            {
                using Process p = Process.Start("docker", $"{accion} {contenedor}")!;
                p.WaitForExit();
                Assert.Equal(0, p.ExitCode);
            }
            foreach (bool conTx in new[] { false, true })
            {
                DbConnection cx = Abrir();
                if (conTx) { Ejecutar(cx, "insert into datos values (9)", cx.BeginTransaction()); }
                Docker("pause");
                var reloj = Stopwatch.StartNew();
                try { cx.Dispose(); } finally { reloj.Stop(); Docker("unpause"); }
                _salida.WriteLine($"{motor} congelada, transaccion {conTx}: {reloj.Elapsed.TotalSeconds:F1} s");
                // Npgsql suma a los 5 s hasta 15 pidiendo la cancelacion por otra conexion.
                Assert.True(reloj.Elapsed < TimeSpan.FromSeconds(25), $"devolver tardo {reloj.Elapsed}");
                Abrir().Dispose();
            }
        }

        private static void Ejecutar(DbConnection cx, string sql, DbTransaction? tx = null)
        {
            using DbCommand k = cx.CreateCommand();
            k.CommandText = sql; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo de la prueba
            k.Transaction = tx;
            k.ExecuteNonQuery();
        }

        private static string Leer(DbConnection cx, string sql)
        {
            try
            {
                using DbCommand k = cx.CreateCommand();
                k.CommandText = sql; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo de la prueba
                return k.ExecuteScalar()?.ToString() ?? "";
            }
            catch (DbException)
            {
                return Falla;
            }
        }

        private static DbConnection Admin(DbConnection cx, params string[] alta)
        {
            cx.Open();
            foreach (string sql in alta) { Ejecutar(cx, sql); }
            return cx;
        }
    }
}
