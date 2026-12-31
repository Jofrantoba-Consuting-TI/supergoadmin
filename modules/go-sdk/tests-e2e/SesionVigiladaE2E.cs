using System;
using System.Data.Common;
using System.Linq;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Adapters.Transporte;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Jofrantoba.Go.ControlPlane.Proceso;
using Npgsql;
using Testcontainers.PostgreSql;
using Xunit;
using Xunit.Abstractions;

namespace Jofrantoba.Go.Sdk.E2E
{
    /// <summary>Auditoria P0-03: revocar o vencer tambien vale para las sesiones ya abiertas. Paridad con SesionVigiladaTest de Java.</summary>
    public sealed class SesionVigiladaE2E : IAsyncLifetime, IRepositorioDescriptor, IProveedorCredencial
    {
        private static readonly byte[] K = Encoding.UTF8.GetBytes("clave-lab-32-bytes-xxxxxxxxxxxxx");
        private readonly PostgreSqlContainer _pg = new PostgreSqlBuilder().WithImage("postgres:16-alpine").Build();
        private readonly PublicadorAuditoriaEnMemoria _eventos = new();
        private readonly ITestOutputHelper _salida;
        private NpgsqlConnection _admin = null!;

        public SesionVigiladaE2E(ITestOutputHelper salida) { _salida = salida; }

        public async Task InitializeAsync()
        {
            await _pg.StartAsync();
            _admin = new NpgsqlConnection(_pg.GetConnectionString());
            _admin.Open();
            using var k = new NpgsqlCommand("create role app login password 'app'; create table pago (importe int); grant all on pago to app", _admin);
            k.ExecuteNonQuery();
        }

        public async Task DisposeAsync()
        {
            _admin.Dispose();
            await _pg.DisposeAsync();
        }

        public Descriptor? Buscar(string e, string r) =>
            new("d", e, r, "POSTGRESQL", "127.0.0.1", _pg.GetMappedPublicPort(5432), "postgres", "SET_ROLE", "x");

        public CredencialEfimera Obtener(Descriptor d) => new("app", "app".ToCharArray(), "", DateTimeOffset.UtcNow.AddHours(1));

        private FuenteDatosMultiTenantPool Fuente() => new(this, this, new PropagadorIdentidadPostgres(), 2,
            BordeBd.Abridor((_, cs) => new NpgsqlConnection(cs), ModoTransporte.Plano, null));

        private ClienteGo Cliente(FuenteDatosMultiTenantPool f)
        {
            var revocaciones = new ListaRevocacionEnMemoria();
            return ClienteGo.Crear().Concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K), revocaciones))
                .Fuente(f).Auditoria(new ProcesoAuditoria(_eventos, K)).Revocador(new RevocarAcceso(revocaciones))
                .Autorizador(new AutorizarOperacion(new RepositorioPoliticaEnMemoria().Define("empresa-a", "caja", "PAGAR")))
                .VigilarSesiones(TimeSpan.FromMilliseconds(200))
                .Construir();
        }

        private static long Numero(DbConnection c, string sql)
        {
            using DbCommand k = c.CreateCommand();
            k.CommandText = sql; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo de la prueba
            return Convert.ToInt64(k.ExecuteScalar());
        }

        private void ComprobarCortada(SesionGo s, string motivo)
        {
            string r = Record.Exception(() => Numero(s.Conexion, "select 1")) == null ? "sigue funcionando" : "ya no funciona";
            _salida.WriteLine($"[GO-SESION] sesion {motivo}: {r}");
            Assert.Equal("ya no funciona", r);
            Assert.False(s.Permite("PAGAR"));
            Assert.Throws<AccesoDenegadoException>(() => s.Exigir("PAGAR"));
            Assert.Contains(_eventos.Eventos(), e => e.Accion == "SESION_CORTADA:" + motivo);
            s.Dispose(); // cerrarla despues no falla ni la devuelve al pool
        }

        [Fact]
        public void Revocar_corta_la_sesion_abierta_y_solo_esa()
        {
            using FuenteDatosMultiTenantPool f = Fuente();
            ClienteGo go = Cliente(f);
            using SesionGo luis = go.AbrirSesion("empresa-a", "caja", "luis", TimeSpan.FromMinutes(10));
            SesionGo ana = go.AbrirSesion("empresa-a", "caja", "ana", TimeSpan.FromMinutes(10));
            Assert.True(ana.Permite("PAGAR"));
            using DbTransaction tx = ana.Conexion.BeginTransaction();
            using (DbCommand k = ana.Conexion.CreateCommand())
            {
                k.Transaction = tx;
                k.CommandText = "insert into pago values (1)";
                k.ExecuteNonQuery();
            }
            go.RevocarUsuario("empresa-a", "ana");
            Thread.Sleep(1000);
            ComprobarCortada(ana, "revocada");
            Assert.Equal(1, Numero(luis.Conexion, "select 1"));
            Assert.Equal(0, Numero(_admin, "select count(*) from pago")); // lo que no confirmo se deshace
            Assert.Equal(1, Numero(_admin, "select count(*) from pg_stat_activity where usename = 'app'")); // la de ana ya no esta
            using SesionGo otra = go.AbrirSesion("empresa-a", "caja", "eva", TimeSpan.FromMinutes(10));
            Assert.Equal(1, Numero(otra.Conexion, "select 1")); // el pool sigue sano
        }

        [Fact]
        public void Una_sesion_no_dura_mas_que_su_concesion()
        {
            using FuenteDatosMultiTenantPool f = Fuente();
            SesionGo s = Cliente(f).AbrirSesion("empresa-a", "caja", "ana", TimeSpan.FromSeconds(1));
            Assert.Equal(1, Numero(s.Conexion, "select 1"));
            Thread.Sleep(1800);
            ComprobarCortada(s, "vencida");
        }
    }
}
