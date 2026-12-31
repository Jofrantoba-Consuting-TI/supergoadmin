using System;
using System.Data.Common;
using System.Threading.Tasks;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Npgsql;
using Testcontainers.PostgreSql;
using Xunit;

namespace Jofrantoba.Go.Adapters.E2E
{
    /// <summary>
    /// ADR-018 - Redimensionado <b>en caliente</b> del pool por (empresa, rol) contra PostgreSQL real
    /// (Testcontainers): el techo se cambia arriba y abajo sin recrear el pool, y la identidad del
    /// usuario final se propaga en el prestamo (leida por current_setting). Paridad con RedimensionarPoolTest.
    /// </summary>
    public sealed class PoolE2E : IAsyncLifetime
    {
        private readonly PostgreSqlContainer _pg = new PostgreSqlBuilder()
            .WithImage("postgres:16-alpine")
            .WithDatabase("appdb").WithUsername("postgres").WithPassword("postgres")
            .Build();

        public Task InitializeAsync() => _pg.StartAsync();
        public Task DisposeAsync() => _pg.DisposeAsync().AsTask();

        // Proveedor con credencial estatica (postgres/postgres): el foco del test es el pool, no OpenBao.
        private sealed class ProveedorEstatico : IProveedorCredencial
        {
            public CredencialEfimera Obtener(Descriptor d) =>
                new("postgres", "postgres".ToCharArray(), "", DateTimeOffset.UtcNow.AddHours(1));
        }

        private FuenteDatosMultiTenantPool Fuente(int tam)
        {
            var d = new Descriptor("d1", "empresa-a", "lectura", "POSTGRESQL",
                _pg.Hostname, _pg.GetMappedPublicPort(5432), "appdb", "SET_ROLE", "static");
            IRepositorioDescriptor repo = new RepoFijo(d);
            AbridorConexionFisica abridor = (desc, usuario, secreto) =>
            {
                var cs = $"Host={desc.Host};Port={desc.Puerto};Database={desc.BaseDatos};Username={usuario};Password={secreto}";
                var cx = new NpgsqlConnection(cs);
                cx.Open();
                return cx;
            };
            return new FuenteDatosMultiTenantPool(repo, new ProveedorEstatico(), new PropagadorIdentidadPostgres(), tam, abridor);
        }

        private sealed class RepoFijo : IRepositorioDescriptor
        {
            private readonly Descriptor _d;
            public RepoFijo(Descriptor d) { _d = d; }
            public Descriptor? Buscar(string empresa, string rol) => _d;
        }

        private static Concesion Concesion()
        {
            var ahora = DateTimeOffset.UtcNow;
            return new Concesion("c1", "empresa-a", "lectura", "ana@empresa-a", ahora, ahora.AddMinutes(15));
        }

        private static string? Escalar(DbConnection cx, string sql)
        {
            using DbCommand cmd = cx.CreateCommand();
            cmd.CommandText = sql; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo de la prueba
            object? v = cmd.ExecuteScalar();
            return v is null or DBNull ? null : v.ToString();
        }

        [Fact]
        public void Redimensiona_en_caliente_y_propaga_identidad_en_conexion_real()
        {
            using FuenteDatosMultiTenantPool fuente = Fuente(5);

            Assert.Equal(0, fuente.MaximoActual("empresa-a", "lectura")); // sin pool todavia

            using (DbConnection c = fuente.GetConnection(Concesion()))
            {
                Assert.Equal("1", Escalar(c, "SELECT 1"));                                  // conexion real operativa
                Assert.Equal("ana@empresa-a", Escalar(c, "SELECT current_setting('go.usuario_final', true)")); // identidad propagada
            }
            Assert.Equal(5, fuente.MaximoActual("empresa-a", "lectura")); // tamaño inicial

            fuente.Redimensionar("empresa-a", "lectura", 12);
            Assert.Equal(12, fuente.MaximoActual("empresa-a", "lectura")); // subio en caliente

            fuente.Redimensionar("empresa-a", "lectura", 3);
            Assert.Equal(3, fuente.MaximoActual("empresa-a", "lectura")); // bajo en caliente

            using (DbConnection c = fuente.GetConnection(Concesion()))
            {
                Assert.Equal("1", Escalar(c, "SELECT 1")); // sigue operativo tras redimensionar
            }
        }

        [Fact]
        public void Redimensionar_inexistente_es_noop_y_tamano_invalido_se_rechaza()
        {
            using FuenteDatosMultiTenantPool fuente = Fuente(5);
            fuente.Redimensionar("empresa-x", "rol-y", 10); // no lanza
            Assert.Equal(0, fuente.MaximoActual("empresa-x", "rol-y"));
            Assert.Throws<ArgumentException>(() => fuente.Redimensionar("empresa-a", "lectura", 0));
        }
    }
}
