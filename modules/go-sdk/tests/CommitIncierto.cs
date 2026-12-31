using System;
using System.Collections.Generic;
using System.Data;
using System.Data.Common;
using System.Text;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Jofrantoba.Go.ControlPlane.Proceso;
using Xunit;

namespace Jofrantoba.Go.Sdk.Tests
{
    /// <summary>
    /// Auditoria P0-05 y P1-03: una transaccion que quiza ya se confirmo no se repite. Paridad con CommitInciertoTest de Java.
    /// </summary>
    public class CommitInciertoTests
    {
        private static readonly byte[] K = Encoding.UTF8.GetBytes("clave-lab-32-bytes-xxxxxxxxxxxxx");
        private static readonly PoliticaReintento Rapida = new() { RetardoBase = TimeSpan.FromMilliseconds(1) };

        /// <summary>Conexion falsa: falla al confirmar o al cerrar.</summary>
        private sealed class Falsa : DbConnection, IFuenteDatosMultiTenant
        {
            public Exception? AlConfirmar, AlCerrar;
            public int Cierres;
            public DbConnection GetConnection(Concesion c) => this;
            [System.Diagnostics.CodeAnalysis.AllowNull] public override string ConnectionString { get; set; } = "";
            public override string Database => "bd";
            public override string DataSource => "falsa";
            public override string ServerVersion => "0";
            public override ConnectionState State => ConnectionState.Open;
            public override void ChangeDatabase(string databaseName) { }
            public override void Open() { }
            public override void Close() { Cierres++; if (AlCerrar != null) { throw AlCerrar; } }
            protected override void Dispose(bool disposing) { if (disposing) { Close(); } }
            protected override DbTransaction BeginDbTransaction(IsolationLevel il) => new Tx(this);
            protected override DbCommand CreateDbCommand() => throw new NotSupportedException();

            private sealed class Tx : DbTransaction
            {
                private readonly Falsa _f;
                public Tx(Falsa f) { _f = f; }
                public override IsolationLevel IsolationLevel => IsolationLevel.ReadCommitted;
                protected override DbConnection DbConnection => _f;
                public override void Commit() { if (_f.AlConfirmar != null) { throw _f.AlConfirmar; } }
                public override void Rollback() { }
            }
        }

        private static ClienteGo.Builder Cliente(Falsa f) => ClienteGo.Crear()
            .Concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K))).Fuente(f);

        private static T Transaccion<T>(Falsa f, Func<SesionGo, DbTransaction, T> trabajo) => Cliente(f).Construir()
            .EnTransaccion("empresa-a", "escritura", "ana", TimeSpan.FromMinutes(5), trabajo, Rapida);

        [Fact]
        public void Commit_sin_respuesta_no_se_repite()
        {
            int veces = 0;
            Assert.Throws<ResultadoInciertoException>(() =>
                Transaccion(new Falsa { AlConfirmar = new FakeDbException("08006") }, (s, tx) => ++veces));
            Assert.Equal(1, veces);
        }

        [Fact]
        public void Commit_rechazado_por_la_bd_si_se_repite()
        {
            int veces = 0;
            Assert.Throws<ReintentosAgotadosException>(() =>
                Transaccion(new Falsa { AlConfirmar = new FakeDbException("40001") }, (s, tx) => ++veces));
            Assert.Equal(4, veces);
        }

        [Fact]
        public void Commit_rechazado_por_una_restriccion_se_informa_tal_cual()
        {
            var e = Assert.Throws<FakeDbException>(() =>
                Transaccion(new Falsa { AlConfirmar = new FakeDbException("23503") }, (s, tx) => 1));
            Assert.Equal("23503", e.SqlState);
        }

        [Fact]
        public void Si_falla_el_cierre_tras_confirmar_se_devuelve_el_resultado()
        {
            int veces = 0;
            Assert.Equal(1, Transaccion(new Falsa { AlCerrar = new FakeDbException("08006") }, (s, tx) => ++veces));
        }

        private sealed class Caida : IPublicadorAuditoria
        {
            public void Publicar(EventoAuditoria evento) => throw new InvalidOperationException("auditoria caida");
        }

        [Fact]
        public void Si_no_se_puede_auditar_la_apertura_la_conexion_se_devuelve()
        {
            var f = new Falsa();
            Assert.Throws<InvalidOperationException>(() => Cliente(f).Auditoria(new ProcesoAuditoria(new Caida(), K)).Construir()
                .AbrirSesion("empresa-a", "lectura", "ana", TimeSpan.FromMinutes(5)));
            Assert.Equal(1, f.Cierres);
        }
    }
}
