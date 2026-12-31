#nullable disable
using System;
using System.Collections.Generic;
using System.Data;
using System.Data.Common;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Xunit;

namespace Jofrantoba.Go.Adapters.Tests
{
    // ---- Dobles ----
    internal sealed class FakeConexion : DbConnection
    {
        public bool Dispuesta;
        public override string ConnectionString { get; set; }
        public override string Database => "appdb";
        public override string DataSource => "fake";
        public override string ServerVersion => "0";
        public override ConnectionState State => Dispuesta ? ConnectionState.Closed : ConnectionState.Open;
        public override void ChangeDatabase(string databaseName) { }
        public override void Open() { }
        public override void Close() { }
        protected override DbTransaction BeginDbTransaction(IsolationLevel il) => throw new NotSupportedException();
        protected override DbCommand CreateDbCommand() => throw new NotSupportedException();
        protected override void Dispose(bool disposing)
        {
            if (disposing) Dispuesta = true;
            base.Dispose(disposing);
        }
    }

    internal sealed class FakePropagador : IPropagadorIdentidad
    {
        public int Aplicaciones;
        public readonly List<string> Usuarios = new();
        public DbConnection Aplicar(DbConnection conexion, Concesion c)
        {
            Aplicaciones++;
            Usuarios.Add(c.UsuarioFinal);
            return conexion;
        }
        public void Revertir(DbConnection conexion) { }
    }

    internal sealed class PropagadorFallando : IPropagadorIdentidad
    {
        private int _restanFallos;
        public PropagadorFallando(int fallos) { _restanFallos = fallos; }
        public DbConnection Aplicar(DbConnection conexion, Concesion c)
        {
            if (_restanFallos > 0) { _restanFallos--; throw new InvalidOperationException("fisica muerta: el SET fallo"); }
            return conexion;
        }
        public void Revertir(DbConnection conexion) { }
    }

    internal sealed class FakeProveedor : IProveedorCredencial
    {
        public int Llamadas;
        public CredencialEfimera Obtener(Descriptor d)
        {
            Llamadas++;
            return new CredencialEfimera("u" + Llamadas, "s".ToCharArray(), "lease", DateTimeOffset.UtcNow.AddMinutes(15));
        }
    }

    internal sealed class FakeRepo : IRepositorioDescriptor
    {
        private readonly Descriptor _d;
        public FakeRepo(Descriptor d) { _d = d; }
        public Descriptor Buscar(string empresa, string rol) => _d;
    }

    public class PoolTests
    {
        private static readonly Descriptor D = new(
            "d1", "empresa-a", "lectura", "POSTGRESQL", "pg", 5432, "appdb", "SET_ROLE", "openbao:x");

        private static Concesion Concesion(string usuario = "ana@empresa-a")
        {
            var ahora = DateTimeOffset.UtcNow;
            return new Concesion("c1", "empresa-a", "lectura", usuario, ahora, ahora.AddMinutes(15));
        }

        private static FuenteDatosMultiTenantPool Fuente(
            int tam, out List<FakeConexion> fisicas, out FakePropagador prop, out FakeProveedor prov, Descriptor desc = null)
        {
            var creadas = new List<FakeConexion>();
            fisicas = creadas;
            prop = new FakePropagador();
            prov = new FakeProveedor();
            AbridorConexionFisica abridor = (d, u, s) =>
            {
                var c = new FakeConexion();
                creadas.Add(c);
                return c;
            };
            return new FuenteDatosMultiTenantPool(new FakeRepo(desc ?? D), prov, prop, tam, abridor);
        }

        [Fact]
        public void Sin_pool_el_maximo_es_cero()
        {
            using var f = Fuente(5, out _, out _, out _);
            Assert.Equal(0, f.MaximoActual("empresa-a", "lectura"));
        }

        [Fact]
        public void Primer_prestamo_crea_el_pool_propaga_identidad_y_toma_credencial()
        {
            using var f = Fuente(5, out var fisicas, out var prop, out var prov);

            using (DbConnection c = f.GetConnection(Concesion()))
            {
                Assert.Equal(ConnectionState.Open, c.State);
            }

            Assert.Equal(5, f.MaximoActual("empresa-a", "lectura")); // tamaño inicial
            Assert.Single(fisicas);                                   // una conexion fisica
            Assert.Equal(1, prov.Llamadas);                           // una credencial dinamica
            Assert.Equal(1, prop.Aplicaciones);                       // identidad propagada en el prestamo
            Assert.Equal("ana@empresa-a", prop.Usuarios[0]);
        }

        [Fact]
        public void Redimensiona_en_caliente_arriba_y_abajo()
        {
            using var f = Fuente(5, out _, out _, out _);
            using (f.GetConnection(Concesion())) { }
            Assert.Equal(5, f.MaximoActual("empresa-a", "lectura"));

            f.Redimensionar("empresa-a", "lectura", 12);
            Assert.Equal(12, f.MaximoActual("empresa-a", "lectura"));

            f.Redimensionar("empresa-a", "lectura", 3);
            Assert.Equal(3, f.MaximoActual("empresa-a", "lectura"));

            using (f.GetConnection(Concesion())) { } // sigue operativo
        }

        [Fact]
        public void Redimensionar_un_pool_inexistente_es_noop()
        {
            using var f = Fuente(5, out _, out _, out _);
            f.Redimensionar("empresa-x", "rol-y", 10); // no lanza
            Assert.Equal(0, f.MaximoActual("empresa-x", "rol-y"));
        }

        [Fact]
        public void Tamano_invalido_es_rechazado()
        {
            using var f = Fuente(5, out _, out _, out _);
            Assert.Throws<ArgumentException>(() => f.Redimensionar("empresa-a", "lectura", 0));
        }

        [Fact]
        public void Reusa_la_conexion_fisica_y_reaplica_identidad_sin_nueva_credencial()
        {
            using var f = Fuente(5, out var fisicas, out var prop, out var prov);

            using (f.GetConnection(Concesion("ana@empresa-a"))) { }   // prestamo 1 -> crea 1 fisica
            using (f.GetConnection(Concesion("bruno@empresa-a"))) { } // prestamo 2 -> reusa la ociosa

            Assert.Single(fisicas);                 // misma conexion fisica reusada
            Assert.Equal(1, prov.Llamadas);         // credencial dinamica solo al crear la fisica
            Assert.Equal(2, prop.Aplicaciones);     // identidad reaplicada en cada prestamo
            Assert.Equal(new[] { "ana@empresa-a", "bruno@empresa-a" }, prop.Usuarios);
        }

        [Fact]
        public void Al_cerrar_la_fuente_se_cierran_las_conexiones_fisicas_ociosas()
        {
            FakeConexion fisica;
            using (var f = Fuente(5, out var fisicas, out _, out _))
            {
                using (f.GetConnection(Concesion())) { } // vuelve a ociosa
                fisica = Assert.Single(fisicas);
                Assert.False(fisica.Dispuesta);
            } // Dispose del pool
            Assert.True(fisica.Dispuesta, "la conexion fisica ociosa se cierra al disponer el pool");
        }

        [Fact]
        public void Fisica_muerta_se_descarta_y_el_siguiente_prestamo_crea_una_fresca()
        {
            // Auto-sanacion tras un corte de red: si una fisica no acepta el SET (sonda de vida), se
            // DESCARTA en vez de re-encolarla; el siguiente prestamo crea una fresca y funciona.
            var creadas = new List<FakeConexion>();
            AbridorConexionFisica abridor = (d, u, s) => { var c = new FakeConexion(); creadas.Add(c); return c; };
            using var f = new FuenteDatosMultiTenantPool(
                new FakeRepo(D), new FakeProveedor(), new PropagadorFallando(1), 5, abridor);

            // 1er prestamo: la fisica "muere" al propagar -> se descarta (fail-closed).
            Assert.Throws<FuenteDatosMultiTenantPool.PoolDatosException>(() => f.GetConnection(Concesion()));
            Assert.Single(creadas);
            Assert.True(creadas[0].Dispuesta, "la fisica muerta se cierra al descartarla (no se re-encola)");

            // 2do prestamo: se crea una fisica FRESCA (la muerta no se reusa) y funciona.
            using (DbConnection c = f.GetConnection(Concesion())) { Assert.Equal(ConnectionState.Open, c.State); }
            Assert.Equal(2, creadas.Count);
            Assert.False(creadas[1].Dispuesta);
            Assert.Equal(5, f.MaximoActual("empresa-a", "lectura")); // el tope no cambia
        }

        [Fact]
        public void Con_el_pool_lleno_espera_un_tiempo_y_falla()
        {
            using FuenteDatosMultiTenantPool fuente = Fuente(1, out _, out _, out _);
            fuente.EsperaMaxima = TimeSpan.FromMilliseconds(200);
            using (fuente.GetConnection(Concesion()))
            {
                var e = Assert.Throws<FuenteDatosMultiTenantPool.PoolDatosException>(() => fuente.GetConnection(Concesion()));
                Assert.IsType<TimeoutException>(e.InnerException);
            }
            fuente.GetConnection(Concesion()).Dispose(); // al devolverse, el pool sigue sirviendo
        }

        [Fact]
        public void Reciclar_cierra_las_ociosas_ya_y_las_prestadas_al_devolverse()
        {
            using FuenteDatosMultiTenantPool fuente = Fuente(2, out List<FakeConexion> fisicas, out _, out _);
            fuente.Reciclar("empresa-a", "lectura"); // sin pool: no-op
            DbConnection prestada = fuente.GetConnection(Concesion());
            fuente.GetConnection(Concesion()).Dispose();

            fuente.Reciclar("empresa-a", "lectura");
            Assert.True(fisicas[1].Dispuesta);
            Assert.False(fisicas[0].Dispuesta); // en uso: no se corta
            prestada.Dispose();
            Assert.True(fisicas[0].Dispuesta);

            fuente.GetConnection(Concesion()).Dispose();
            Assert.Equal(3, fisicas.Count);
        }

        [Fact]
        public void La_vida_de_una_conexion_nunca_pasa_de_30_minutos()
        {
            var ahora = DateTimeOffset.UtcNow;
            TimeSpan Vida(TimeSpan ttl) => FuenteDatosMultiTenantPool.RetirarEn(ahora, ahora + ttl) - ahora;
            Assert.Equal(TimeSpan.FromMinutes(30), Vida(TimeSpan.Zero)); // el proveedor no informa TTL
            Assert.Equal(TimeSpan.FromMinutes(30), Vida(TimeSpan.FromHours(8)));
            Assert.InRange(Vida(TimeSpan.FromMinutes(10)), TimeSpan.FromMinutes(7), TimeSpan.FromMinutes(8));
        }

        [Fact]
        public void Sin_descriptor_falla_cerrado()
        {
            AbridorConexionFisica abridor = (d, u, s) => new FakeConexion();
            using var f = new FuenteDatosMultiTenantPool(
                new FakeRepo(null), new FakeProveedor(), new FakePropagador(), 5, abridor);
            Assert.Throws<KeyNotFoundException>(() => f.GetConnection(Concesion()));
        }
    }
}
