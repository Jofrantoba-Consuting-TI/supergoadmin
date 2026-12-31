#nullable disable
using System;
using System.Data;
using System.Data.Common;
using System.Text;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Jofrantoba.Go.ControlPlane.Proceso;
using Jofrantoba.Go.Sdk;
using Xunit;

namespace Jofrantoba.Go.Sdk.Tests
{
    internal sealed class FakeDbException : DbException
    {
        private readonly string _s;
        public FakeDbException(string sqlState) : base("fake " + sqlState) { _s = sqlState; }
        public override string SqlState => _s;
    }

    internal sealed class FakeTx : DbTransaction
    {
        private readonly FakeFuenteTx _f;
        private readonly DbConnection _c;
        public FakeTx(FakeFuenteTx f, DbConnection c) { _f = f; _c = c; }
        public override IsolationLevel IsolationLevel => IsolationLevel.ReadCommitted;
        protected override DbConnection DbConnection => _c;
        public override void Commit() => _f.Commits++;
        public override void Rollback() => _f.Rollbacks++;
    }

    internal sealed class FakeConexionTx : DbConnection
    {
        private readonly FakeFuenteTx _f;
        public FakeConexionTx(FakeFuenteTx f) { _f = f; }
        public override string ConnectionString { get; set; }
        public override string Database => "appdb";
        public override string DataSource => "fake";
        public override string ServerVersion => "0";
        public override ConnectionState State => ConnectionState.Open;
        public override void ChangeDatabase(string databaseName) { }
        public override void Open() { }
        public override void Close() { }
        protected override DbTransaction BeginDbTransaction(IsolationLevel il) => new FakeTx(_f, this);
        protected override DbCommand CreateDbCommand() => throw new NotSupportedException();
    }

    internal sealed class FakeFuenteTx : IFuenteDatosMultiTenant
    {
        public int Commits, Rollbacks, Conexiones;
        public DbConnection GetConnection(Concesion concesion)
        {
            Conexiones++;
            return new FakeConexionTx(this);
        }
    }

    public class ResilienciaTests
    {
        private static readonly byte[] KIndex = Encoding.UTF8.GetBytes("indice-lab-32-bytes-xxxxxxxxxxxx");
        private static readonly byte[] KSeal = Encoding.UTF8.GetBytes("sello-lab-32-bytes-aes256-xxxxxx");

        private static readonly PoliticaReintento Rapida =
            new() { MaxIntentos = 5, RetardoBase = TimeSpan.FromMilliseconds(1), RetardoTope = TimeSpan.FromMilliseconds(5) };

        private static ClienteGo Cliente(FakeFuenteTx fuente) =>
            ClienteGo.Crear()
                .Concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(KIndex, KSeal)))
                .Fuente(fuente)
                .Construir();

        [Theory]
        [InlineData("40P01", true)]   // deadlock_detected
        [InlineData("40001", true)]   // serialization_failure
        [InlineData("57014", true)]   // query_canceled (timeout)
        [InlineData("08006", true)]   // connection_failure
        [InlineData("08001", true)]   // sqlclient_unable_to_establish
        [InlineData("53200", true)]   // out_of_memory
        [InlineData("53100", true)]   // disk_full
        [InlineData("57P01", true)]   // admin_shutdown
        [InlineData("42601", false)]  // syntax_error (permanente)
        [InlineData("23505", false)]  // unique_violation (permanente)
        public void Clasifica_transitorios_por_sqlstate(string sqlState, bool esperado)
        {
            Assert.Equal(esperado, PoliticaReintento.EsTransitorioPorDefecto(new FakeDbException(sqlState)));
        }

        [Fact]
        public void Timeout_es_transitorio_y_excepcion_normal_no()
        {
            Assert.True(PoliticaReintento.EsTransitorioPorDefecto(new TimeoutException()));
            Assert.False(PoliticaReintento.EsTransitorioPorDefecto(new InvalidOperationException()));
            Assert.True(PoliticaReintento.EsTransitorioPorDefecto(new Exception("wrap", new FakeDbException("40P01"))));
        }

        [Fact]
        public void Reintenta_y_tiene_exito_tras_deadlocks()
        {
            var fuente = new FakeFuenteTx();
            int llamadas = 0;
            int r = Cliente(fuente).EnTransaccion("empresa-a", "lectura", "ana@empresa-a", TimeSpan.FromMinutes(5),
                (s, tx) =>
                {
                    llamadas++;
                    if (llamadas <= 2) throw new FakeDbException("40P01"); // deadlock dos veces
                    return 42;
                }, Rapida);

            Assert.Equal(42, r);
            Assert.Equal(3, llamadas);
            Assert.Equal(1, fuente.Commits);      // solo el intento bueno commitea
            Assert.Equal(2, fuente.Rollbacks);    // los dos fallidos hacen rollback (pool limpio)
            Assert.Equal(3, fuente.Conexiones);   // sesion+conexion fresca por intento
        }

        [Fact]
        public void Error_permanente_no_se_reintenta()
        {
            var fuente = new FakeFuenteTx();
            int llamadas = 0;
            Assert.Throws<FakeDbException>(() => Cliente(fuente).EnTransaccion(
                "empresa-a", "lectura", "ana@empresa-a", TimeSpan.FromMinutes(5),
                (s, tx) => { llamadas++; throw new FakeDbException("42601"); }, Rapida));

            Assert.Equal(1, llamadas);            // no reintenta un error permanente
            Assert.Equal(1, fuente.Rollbacks);
            Assert.Equal(0, fuente.Commits);
        }

        [Fact]
        public void Agota_reintentos_y_falla_cerrado()
        {
            var fuente = new FakeFuenteTx();
            var pol = new PoliticaReintento { MaxIntentos = 3, RetardoBase = TimeSpan.FromMilliseconds(1) };
            int llamadas = 0;

            var ex = Assert.Throws<ReintentosAgotadosException>(() => Cliente(fuente).EnTransaccion(
                "empresa-a", "lectura", "ana@empresa-a", TimeSpan.FromMinutes(5),
                (s, tx) => { llamadas++; throw new FakeDbException("40P01"); }, pol));

            Assert.Equal(3, ex.Intentos);
            Assert.IsType<FakeDbException>(ex.InnerException);
            Assert.Equal(3, llamadas);
            Assert.Equal(3, fuente.Rollbacks);
        }

        [Fact]
        public void Exito_al_primer_intento_no_reintenta()
        {
            var fuente = new FakeFuenteTx();
            int r = Cliente(fuente).EnTransaccion("empresa-a", "lectura", "ana@empresa-a", TimeSpan.FromMinutes(5),
                (s, tx) => 7, Rapida);

            Assert.Equal(7, r);
            Assert.Equal(1, fuente.Commits);
            Assert.Equal(0, fuente.Rollbacks);
        }
    }
}
