using System;
using System.Data.Common;
using System.Text;
using System.Threading.Tasks;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Jofrantoba.Go.ControlPlane.Proceso;
using Jofrantoba.Go.Sdk;
using Npgsql;
using Testcontainers.PostgreSql;
using Xunit;

[assembly: CollectionBehavior(DisableTestParallelization = true)]

namespace Jofrantoba.Go.Sdk.E2E
{
    /// <summary>
    /// Costura completa del SDK contra PostgreSQL real (Testcontainers): la fachada
    /// <see cref="ClienteGo"/> cableada con el <b>pool real</b> y el propagador real abre una
    /// sesion y entrega una conexion con identidad del usuario final, sin que la app vea secretos.
    /// </summary>
    public sealed class FlujoFachadaE2E : IAsyncLifetime
    {
        private static readonly byte[] KIndex = Encoding.UTF8.GetBytes("indice-lab-32-bytes-xxxxxxxxxxxx");
        private static readonly byte[] KSeal = Encoding.UTF8.GetBytes("sello-lab-32-bytes-aes256-xxxxxx");
        private static readonly byte[] KAudit = Encoding.UTF8.GetBytes("clave-cadena-lab-32-bytes-xxxxxx");

        private readonly PostgreSqlContainer _pg = new PostgreSqlBuilder()
            .WithImage("postgres:16-alpine")
            .WithDatabase("appdb").WithUsername("postgres").WithPassword("postgres")
            .Build();

        public Task InitializeAsync() => _pg.StartAsync();
        public Task DisposeAsync() => _pg.DisposeAsync().AsTask();

        private sealed class ProveedorEstatico : IProveedorCredencial
        {
            public CredencialEfimera Obtener(Descriptor d) =>
                new("postgres", "postgres".ToCharArray(), "", DateTimeOffset.UtcNow.AddHours(1));
        }

        private sealed class RepoFijo : IRepositorioDescriptor
        {
            private readonly Descriptor _d;
            public RepoFijo(Descriptor d) { _d = d; }
            public Descriptor? Buscar(string empresa, string rol) => _d;
        }

        private (ClienteGo cliente, FuenteDatosMultiTenantPool pool, PublicadorAuditoriaEnMemoria pub) Cablear()
        {
            var registro = new RegistroConcesionCifradoEnMemoria(KIndex, KSeal);
            var revocaciones = new ListaRevocacionEnMemoria();
            var concesiones = new ProcesoConcesion(registro, revocaciones);

            var d = new Descriptor("d1", "empresa-a", "lectura", "POSTGRESQL",
                _pg.Hostname, _pg.GetMappedPublicPort(5432), "appdb", "SET_ROLE", "static");
            AbridorConexionFisica abridor = (desc, usuario, secreto) =>
            {
                var cx = new NpgsqlConnection(
                    $"Host={desc.Host};Port={desc.Puerto};Database={desc.BaseDatos};Username={usuario};Password={secreto}");
                cx.Open();
                return cx;
            };
            var pool = new FuenteDatosMultiTenantPool(new RepoFijo(d), new ProveedorEstatico(),
                new PropagadorIdentidadPostgres(), 5, abridor);

            var pub = new PublicadorAuditoriaEnMemoria();
            var auditoria = new ProcesoAuditoria(pub, KAudit);
            var politica = new RepositorioPoliticaEnMemoria().Define("empresa-a", "lectura", "SELECT");

            ClienteGo cliente = ClienteGo.Crear()
                .Concesiones(concesiones)
                .Fuente(pool)
                .Auditoria(auditoria)
                .Autorizador(new AutorizarOperacion(politica, auditoria))
                .Revocador(new RevocarAcceso(revocaciones))
                .Construir();

            return (cliente, pool, pub);
        }

        private static string? Escalar(DbConnection cx, string sql)
        {
            using DbCommand cmd = cx.CreateCommand();
            cmd.CommandText = sql; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo de la prueba
            object? v = cmd.ExecuteScalar();
            return v is null or DBNull ? null : v.ToString();
        }

        [Fact]
        public void Abrir_sesion_entrega_conexion_real_con_identidad_sin_secretos()
        {
            (ClienteGo cliente, FuenteDatosMultiTenantPool pool, PublicadorAuditoriaEnMemoria pub) = Cablear();
            using (pool)
            {
                using (SesionGo s = cliente.AbrirSesion("empresa-a", "lectura", "ana@empresa-a", TimeSpan.FromMinutes(15)))
                {
                    Assert.Equal("1", Escalar(s.Conexion, "SELECT 1"));                                              // conexion real
                    Assert.Equal("ana@empresa-a", Escalar(s.Conexion, "SELECT current_setting('go.usuario_final', true)")); // identidad
                    Assert.True(s.Permite("SELECT"));                                                                 // autorizacion default-deny
                    Assert.False(s.Permite("DROP"));
                }
                Assert.Equal("ABRIR_SESION", pub.Eventos()[0].Accion);
                Assert.Equal("CERRAR_SESION", pub.Eventos()[^1].Accion);
                Assert.True(ProcesoAuditoria.VerificarCadena(KAudit, pub.Eventos()));
            }
        }

        [Fact]
        public void Revocar_corta_la_resolucion_aunque_la_concesion_siga_vigente_en_el_tiempo()
        {
            (ClienteGo cliente, FuenteDatosMultiTenantPool pool, _) = Cablear();
            using (pool)
            {
                using SesionGo s = cliente.AbrirSesion("empresa-a", "lectura", "ana@empresa-a", TimeSpan.FromMinutes(30));
                Assert.NotNull(cliente.Resolver(s.Token));
                cliente.RevocarUsuario("empresa-a", "ana@empresa-a");
                Assert.Null(cliente.Resolver(s.Token));
            }
        }
    }
}
