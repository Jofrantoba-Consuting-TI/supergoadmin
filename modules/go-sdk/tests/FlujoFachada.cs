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
    // Conexion falsa: el SDK solo la obtiene, expone y la devuelve en Dispose.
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
        public override void Close() { Dispuesta = true; }
        protected override DbTransaction BeginDbTransaction(IsolationLevel il) => throw new NotSupportedException();
        protected override DbCommand CreateDbCommand() => throw new NotSupportedException();
        protected override void Dispose(bool disposing)
        {
            if (disposing) Dispuesta = true;
            base.Dispose(disposing);
        }
    }

    internal sealed class FakeFuente : IFuenteDatosMultiTenant
    {
        public Concesion UltimaConcesion;
        public FakeConexion Ultima;
        public DbConnection GetConnection(Concesion concesion)
        {
            UltimaConcesion = concesion;
            Ultima = new FakeConexion();
            return Ultima;
        }
    }

    public class FlujoFachadaTests
    {
        private static readonly byte[] KIndex = Encoding.UTF8.GetBytes("indice-lab-32-bytes-xxxxxxxxxxxx");
        private static readonly byte[] KSeal = Encoding.UTF8.GetBytes("sello-lab-32-bytes-aes256-xxxxxx");
        private static readonly byte[] KAudit = Encoding.UTF8.GetBytes("clave-cadena-lab-32-bytes-xxxxxx");

        private static ClienteGo Construir(
            out RegistroConcesionCifradoEnMemoria registro,
            out FakeFuente fuente,
            out PublicadorAuditoriaEnMemoria pub,
            out ProcesoConcesion concesiones)
        {
            registro = new RegistroConcesionCifradoEnMemoria(KIndex, KSeal);
            var revocaciones = new ListaRevocacionEnMemoria();
            concesiones = new ProcesoConcesion(registro, revocaciones);
            fuente = new FakeFuente();
            pub = new PublicadorAuditoriaEnMemoria();
            var auditoria = new ProcesoAuditoria(pub, KAudit);
            var politica = new RepositorioPoliticaEnMemoria().Define("empresa-a", "lectura", "SELECT");
            return ClienteGo.Crear()
                .Concesiones(concesiones)
                .Fuente(fuente)
                .Auditoria(auditoria)
                .Autorizador(new AutorizarOperacion(politica, auditoria))
                .Revocador(new RevocarAcceso(revocaciones))
                .Construir();
        }

        [Fact]
        public void Abrir_sesion_emite_conecta_audita_y_no_filtra_secretos()
        {
            ClienteGo cliente = Construir(out var registro, out var fuente, out var pub, out _);

            using SesionGo s = cliente.AbrirSesion("empresa-a", "lectura", "ana@empresa-a", TimeSpan.FromMinutes(15));

            Assert.False(string.IsNullOrEmpty(s.Token));
            Assert.Equal("ana@empresa-a", s.Concesion.UsuarioFinal);
            Assert.Equal("ana@empresa-a", fuente.UltimaConcesion.UsuarioFinal); // la fuente recibio la concesion
            Assert.Equal(ConnectionState.Open, s.Conexion.State);
            Assert.Equal("ABRIR_SESION", pub.Eventos()[0].Accion);

            // GO-01: ni el usuario ni el token estan en claro en el registro cifrado
            Assert.False(registro.AlgunBlobContieneTexto("ana@empresa-a"));
            Assert.False(registro.AlgunBlobContieneTexto(s.Token));
        }

        [Fact]
        public void Autorizacion_es_default_deny()
        {
            ClienteGo cliente = Construir(out _, out _, out _, out _);
            using SesionGo s = cliente.AbrirSesion("empresa-a", "lectura", "ana@empresa-a", TimeSpan.FromMinutes(15));

            Assert.True(s.Permite("SELECT"));
            Assert.False(s.Permite("DROP"));
            Assert.Throws<AccesoDenegadoException>(() => s.Exigir("DROP"));
        }

        [Fact]
        public void Revocar_usuario_corta_la_resolucion_del_token()
        {
            ClienteGo cliente = Construir(out _, out _, out _, out _);
            using SesionGo s = cliente.AbrirSesion("empresa-a", "lectura", "ana@empresa-a", TimeSpan.FromMinutes(30));

            Assert.NotNull(cliente.Resolver(s.Token));
            cliente.RevocarUsuario("empresa-a", "ana@empresa-a");
            Assert.Null(cliente.Resolver(s.Token)); // fail-closed tras el corte
        }

        [Fact]
        public void Cerrar_la_sesion_devuelve_la_conexion_y_audita()
        {
            ClienteGo cliente = Construir(out _, out var fuente, out var pub, out _);
            SesionGo s = cliente.AbrirSesion("empresa-a", "lectura", "ana@empresa-a", TimeSpan.FromMinutes(15));
            FakeConexion cx = fuente.Ultima;

            s.Dispose();

            Assert.True(cx.Dispuesta, "la conexion se devuelve/cierra al disponer la sesion");
            Assert.Equal("CERRAR_SESION", pub.Eventos()[^1].Accion);
            // cadena de auditoria integra (ABRIR -> CERRAR)
            Assert.True(ProcesoAuditoria.VerificarCadena(KAudit, pub.Eventos()));
        }

        [Fact]
        public void El_builder_exige_concesiones_y_fuente()
        {
            Assert.Throws<InvalidOperationException>(() => ClienteGo.Crear().Construir());

            var concesiones = new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(KIndex, KSeal));
            Assert.Throws<InvalidOperationException>(() => ClienteGo.Crear().Concesiones(concesiones).Construir());
        }
    }
}
