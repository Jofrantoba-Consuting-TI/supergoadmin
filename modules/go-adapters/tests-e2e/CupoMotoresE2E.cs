using System;
using System.Collections.Generic;
using System.Data.Common;
using System.Diagnostics;
using System.Threading;
using System.Threading.Tasks;
using Jofrantoba.Go.Adapters.Cupo;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Adapters.Rotacion;
using Jofrantoba.Go.Adapters.Transporte;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Microsoft.Data.SqlClient;
using MySqlConnector;
using Oracle.ManagedDataAccess.Client;
using StackExchange.Redis;
using Testcontainers.MsSql;
using Testcontainers.MySql;
using Testcontainers.Oracle;
using Testcontainers.Redis;
using Xunit;

namespace Jofrantoba.Go.Adapters.E2E
{
    /// <summary>
    /// Escenario comun a los cuatro motores: dos servicios del mismo tenant pasan de 2 a 4 replicas y se
    /// cuentan, <b>en el servidor</b>, las conexiones abiertas. Paridad con EscalarConCupo de Java.
    /// </summary>
    internal static class EscalarConCupo
    {
        private const int Limite = 6;

        private sealed class Repo : IRepositorioDescriptor
        {
            private readonly string _motor, _bd;
            private readonly int _puerto;
            public Repo(string motor, int puerto, string bd) { _motor = motor; _puerto = puerto; _bd = bd; }
            public Descriptor? Buscar(string e, string r) => new("d", e, r, _motor, "127.0.0.1", _puerto, _bd, "SET_ROLE", "x");
        }

        private sealed class Proveedor : IProveedorCredencial
        {
            private readonly string _usuario, _clave;
            public Proveedor(string usuario, string clave) { _usuario = usuario; _clave = clave; }
            public CredencialEfimera Obtener(Descriptor d) =>
                new(_usuario, _clave.ToCharArray(), "l", DateTimeOffset.UtcNow.AddHours(1));
        }

        /// <param name="operacion">Trabajo de unos 10 ms en el dialecto del motor.</param>
        /// <param name="conteo">Consulta que cuenta en el servidor las sesiones del usuario de la aplicacion.</param>
        public static void Verificar(IConnectionMultiplexer mux, string motor, int puerto, string bd, string usuario, string clave,
            IPropagadorIdentidad propagador, Func<string, DbConnection> crear, string operacion, DbConnection admin, string conteo)
        {
            string empresa = "escala-" + motor;
            new ControlCuposValkey(mux.GetDatabase(), Limite, "go:").DeclararLibroNuevo();
            ControlCuposValkey Control() => new(mux.GetDatabase(), Limite, "go:");
            var replicas = new List<FuenteDatosMultiTenantPool>();
            var hilos = new List<Thread>();
            int[] atendidas = new int[4];
            Exception? fallo = null;
            long maximo = 0;
            bool fin = false;
            try
            {
                using DbCommand contar = admin.CreateCommand();
                contar.CommandText = conteo; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo de la prueba
                for (int ola = 0; ola < 2; ola++)
                {
                    foreach (string rol in new[] { "lectura", "escritura" })
                    {
                        int n = replicas.Count;
                        var f = new FuenteDatosMultiTenantPool(new Repo(motor, puerto, bd), new Proveedor(usuario, clave), propagador, 10,
                            BordeBd.Abridor((_, cs) => crear(cs), ModoTransporte.Plano, null),
                            null, new OpcionesCupo(Control().ReteniendoInciertos(), TimeSpan.FromSeconds(10)));
                        replicas.Add(f);
                        for (int h = 0; h < 6; h++)
                        {
                            var t = new Thread(() =>
                            {
                                while (!Volatile.Read(ref fin))
                                {
                                    try
                                    {
                                        var ahora = DateTimeOffset.UtcNow;
                                        using var cx = f.GetConnection(new Concesion("c", empresa, rol, "ana", ahora, ahora.AddMinutes(15)));
                                        using var q = cx.CreateCommand();
                                        q.CommandText = operacion; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo de la prueba
                                        q.ExecuteNonQuery();
                                        Interlocked.Increment(ref atendidas[n]);
                                    }
                                    catch (Exception e) { Interlocked.CompareExchange(ref fallo, e, null); }
                                }
                            });
                            t.Start();
                            hilos.Add(t);
                        }
                    }
                    var reloj = Stopwatch.StartNew();
                    while (reloj.Elapsed < TimeSpan.FromSeconds(4))
                    {
                        maximo = Math.Max(maximo, Convert.ToInt64(contar.ExecuteScalar()));
                        Thread.Sleep(10);
                    }
                }
            }
            finally
            {
                Volatile.Write(ref fin, true);
                hilos.ForEach(t => t.Join());
                replicas.ForEach(r => r.Dispose());
            }
            // Un exceso suele venir de una conexion que fallo: se muestra junto.
            Assert.True(maximo is > 0 and <= Limite, $"abiertas en {motor}: {maximo}\n{fallo}");
            Assert.True(fallo == null, fallo?.ToString());
            Assert.All(atendidas, n => Assert.True(n > 20, string.Join(",", atendidas)));
            Thread.Sleep(300);
            Assert.Equal(0, Control().EnUso(empresa));
            Aislar(mux, new Descriptor("d", empresa, "lectura", motor, "127.0.0.1", puerto, bd, "SET_ROLE", "x"),
                usuario, clave, propagador, crear, admin);
        }

        /// <summary>Valkey deja de responder a una replica cuando <c>Cortado</c>.</summary>
        private sealed class ConCorte : IControlCupos
        {
            private readonly IControlCupos _c;
            public volatile bool Cortado;
            public ConCorte(IControlCupos c) { _c = c; }
            private IControlCupos C => Cortado ? throw new InvalidOperationException("Valkey no responde") : _c;
            public TimeSpan Vigencia => _c.Vigencia;
            public bool Adquirir(string e, string p, string x) => C.Adquirir(e, p, x);
            public bool Renovar(string e, string p, IReadOnlyCollection<string> x) => C.Renovar(e, p, x);
            public bool Ceder(string e, string p, string x, bool o, bool t) => C.Ceder(e, p, x, o, t);
            public void Liberar(string e, string p, string x) => C.Liberar(e, p, x);
            public void Descartar(string e, string p, string x) => C.Descartar(e, p, x);
            public void Abriendo(string e, string p, string x, SesionBd s) => C.Abriendo(e, p, x, s);
            public bool Abierta(string e, string p, string x) => C.Abierta(e, p, x);
            public void Dudoso(string e, string p, string x) => C.Dudoso(e, p, x);
            public bool Retiene => _c.Retiene;
            public long EnUso(string e) => C.EnUso(e);
        }

        /// <summary>
        /// Una replica pierde Valkey con una conexion abierta: su lugar no se libera hasta que este servidor confirme el cierre.
        /// </summary>
        private static void Aislar(IConnectionMultiplexer mux, Descriptor d, string usuario, string clave,
            IPropagadorIdentidad propagador, Func<string, DbConnection> crear, DbConnection admin)
        {
            ControlCuposValkey control = new ControlCuposValkey(mux.GetDatabase(), 1, "go:", TimeSpan.FromSeconds(1)).ReteniendoInciertos();
            var conCorte = new ConCorte(control);
            var repo = new Repo(d.Motor, d.Puerto, d.BaseDatos);
            var conciliador = new ConciliadorCupos(control, repo, new TerminadorSesionesAdoNet(_ =>
            {
                var otra = (DbConnection)((ICloneable)admin).Clone();
                otra.Open();
                return otra;
            }));
            DateTimeOffset ahora = DateTimeOffset.UtcNow;
            using (var f = new FuenteDatosMultiTenantPool(repo, new Proveedor(usuario, clave), propagador, 10,
                BordeBd.Abridor((_, cs) => crear(cs), ModoTransporte.Plano, null), null, new OpcionesCupo(conCorte, TimeSpan.FromSeconds(10))))
            using (f.GetConnection(new Concesion("c", d.Empresa, d.Rol, "ana", ahora, ahora.AddMinutes(15))))
            {
                conCorte.Cortado = true;
                Thread.Sleep(1500);
                Assert.False(control.Adquirir(d.Empresa, "otra", "q"), "lugar liberado con la sesion abierta en " + d.Motor);
                Assert.Equal(new ConciliadorCupos.Resultado(0, 1), conciliador.Conciliar());
            }
            var reloj = Stopwatch.StartNew();
            while (conciliador.Conciliar().Retenidos > 0)
            {
                Assert.True(reloj.Elapsed < TimeSpan.FromSeconds(10), "no se comprobo el cierre en " + d.Motor);
                Thread.Sleep(100);
            }
            Assert.True(control.Adquirir(d.Empresa, "otra", "q"));
        }
    }

    /// <summary>CR-G3-9 - El cupo limita las conexiones abiertas en MySQL, SQL Server y Oracle. Paridad con CupoPoolMotoresTest.</summary>
    public sealed class CupoMotoresE2E : IAsyncLifetime
    {
        private const string Clave = "Clave_Lab_2026";
        private readonly RedisContainer _vk = new RedisBuilder().WithImage("valkey/valkey:8.1-alpine").Build();
        private ConnectionMultiplexer _mux = null!;

        public async Task InitializeAsync()
        {
            await _vk.StartAsync();
            _mux = await ConnectionMultiplexer.ConnectAsync(_vk.GetConnectionString());
        }

        public async Task DisposeAsync()
        {
            _mux.Dispose();
            await _vk.DisposeAsync();
        }

        [Fact]
        public async Task Mysql()
        {
            await using MySqlContainer c = new MySqlBuilder().WithImage("mysql:8.0").WithUsername("root").WithPassword(Clave).Build();
            await c.StartAsync();
            using DbConnection admin = Admin(new MySqlConnection(new MySqlConnectionStringBuilder(c.GetConnectionString())
                { Database = "", AllowPublicKeyRetrieval = true }.ConnectionString),
                "create database bd",
                "create user 'app'@'%' identified with mysql_native_password by '" + Clave + "'",
                "grant all on bd.* to 'app'@'%'");
            EscalarConCupo.Verificar(_mux, "MYSQL", c.GetMappedPublicPort(3306), "bd", "app", Clave,
                new PropagadorIdentidadMysql(), cs => new MySqlConnection(cs), "select sleep(0.01)", admin,
                "select count(*) from information_schema.processlist where user = 'app'");
        }

        [Fact]
        public async Task Sqlserver()
        {
            await using MsSqlContainer c = new MsSqlBuilder().WithImage("mcr.microsoft.com/mssql/server:2022-CU14-ubuntu-22.04").Build();
            await c.StartAsync();
            using DbConnection admin = Admin(new SqlConnection(c.GetConnectionString()),
                "create login app with password = '" + Clave + "'");
            EscalarConCupo.Verificar(_mux, "SQLSERVER", c.GetMappedPublicPort(1433), "master", "app", Clave,
                new PropagadorIdentidadMultimotor(), cs => new SqlConnection(cs), "waitfor delay '00:00:00.010'", admin,
                "select count(*) from sys.dm_exec_sessions where login_name = 'app'");
        }

        [Fact]
        public async Task Oracle()
        {
            await using OracleContainer c = new OracleBuilder().WithImage("gvenzl/oracle-xe:21.3.0-slim-faststart").WithPassword(Clave).Build();
            await c.StartAsync();
            int puerto = c.GetMappedPublicPort(1521);
            using DbConnection admin = Admin(new OracleConnection($"Data Source=//127.0.0.1:{puerto}/XEPDB1;User Id=system;Password={Clave}"),
                "create user app identified by \"" + Clave + "\"", "grant create session to app");
            EscalarConCupo.Verificar(_mux, "ORACLE", puerto, "XEPDB1", "app", Clave,
                new PropagadorIdentidadMultimotor(), cs => new OracleConnection(cs), "begin dbms_session.sleep(0.01); end;", admin,
                "select count(*) from v$session where username = 'APP'");
        }

        private static DbConnection Admin(DbConnection cx, params string[] alta)
        {
            cx.Open();
            foreach (string sql in alta)
            {
                using DbCommand k = cx.CreateCommand();
                k.CommandText = sql; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo de la prueba
                k.ExecuteNonQuery();
            }
            return cx;
        }
    }
}
