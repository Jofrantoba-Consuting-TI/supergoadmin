#nullable disable
using System;
using System.Collections.Generic;
using System.Linq;
using System.Text;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Jofrantoba.Go.ControlPlane.Proceso;
using Xunit;

namespace Jofrantoba.Go.Sdk.Tests
{
    /// <summary>Quien es y de que empresa lo dice el token, no la app. Paridad con SesionConTokenTest.</summary>
    public class SesionConTokenTests : IVerificadorIdentidad
    {
        private static readonly TimeSpan Ttl = TimeSpan.FromMinutes(15);
        private static readonly byte[] K = Encoding.UTF8.GetBytes("clave-lab-de-32-bytes-xxxxxxxxxx");

        private readonly FakeFuente _fuente = new();
        private readonly PublicadorAuditoriaEnMemoria _eventos = new();
        private DateTimeOffset _emitida = DateTimeOffset.UtcNow.AddSeconds(-10);
        private DateTimeOffset _expira = DateTimeOffset.UtcNow.AddHours(1);
        private int _verificaciones;
        private HashSet<string> _roles = new() { "lectura" };

        public IdentidadVerificada Verificar(string token)
        {
            _verificaciones++;
            return token == "bueno"
                ? new IdentidadVerificada("ana", "empresa-a", _roles, _emitida, _expira)
                : throw new IdentidadRechazadaException("token de identidad rechazado");
        }

        private ClienteGo Cliente(bool conVerificador = true)
        {
            var revocaciones = new ListaRevocacionEnMemoria();
            ClienteGo.Builder b = ClienteGo.Crear()
                .Concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K), revocaciones))
                .Fuente(_fuente)
                .Auditoria(new ProcesoAuditoria(_eventos, K))
                .Revocador(new RevocarAcceso(revocaciones));
            return (conVerificador ? b.Verificador(this) : b).Construir();
        }

        [Fact]
        public void Empresa_y_usuario_salen_del_token()
        {
            using SesionGo s = Cliente().AbrirSesionConToken("bueno", "lectura", Ttl);
            Assert.Equal(("empresa-a", "ana"), (s.Concesion.Empresa, s.Concesion.UsuarioFinal));
        }

        [Fact]
        public void Sin_token_valido_o_sin_el_rol_no_se_abre_conexion()
        {
            ClienteGo go = Cliente();
            Assert.Throws<IdentidadRechazadaException>(() => go.AbrirSesionConToken("malo", "lectura", Ttl));
            Assert.Throws<AccesoDenegadoException>(() => go.AbrirSesionConToken("bueno", "admin", Ttl));
            Assert.Null(_fuente.Ultima);
            Assert.Equal("SESION_DENEGADA", _eventos.Eventos().Last().Accion);
        }

        [Fact]
        public void Con_verificador_no_se_acepta_la_identidad_como_texto()
        {
            ClienteGo go = Cliente();
            Assert.Throws<InvalidOperationException>(() => go.AbrirSesion("empresa-b", "lectura", "ana", Ttl));
            Assert.Throws<InvalidOperationException>(() => go.EnTransaccion("empresa-b", "lectura", "ana", Ttl, (s, tx) => 1));
            Assert.Throws<InvalidOperationException>(() => go.EnTransaccion("empresa-b", "lectura", "ana", Ttl, (s, tx) => { }));
            Assert.Throws<InvalidOperationException>(() => Cliente(false).AbrirSesionConToken("bueno", "lectura", Ttl));
            Assert.Null(_fuente.Ultima);
        }

        [Fact]
        public void La_concesion_no_dura_mas_que_el_token()
        {
            _expira = DateTimeOffset.UtcNow.AddSeconds(60);
            using (SesionGo s = Cliente().AbrirSesionConToken("bueno", "lectura", Ttl))
            {
                Assert.True(s.Concesion.ExpiraEn <= _expira.AddSeconds(1));
            }
            _expira = DateTimeOffset.UtcNow.AddSeconds(-1);
            Assert.Throws<IdentidadRechazadaException>(() => Cliente().AbrirSesionConToken("bueno", "lectura", Ttl));
        }

        [Fact]
        public void Revocado_el_usuario_su_token_anterior_no_sirve_y_uno_nuevo_si()
        {
            ClienteGo go = Cliente();
            go.RevocarUsuario("empresa-a", "ana");
            Assert.Throws<AccesoDenegadoException>(() => go.AbrirSesionConToken("bueno", "lectura", Ttl));
            _emitida = DateTimeOffset.UtcNow.AddSeconds(1);
            go.AbrirSesionConToken("bueno", "lectura", Ttl).Dispose();
        }

        [Fact]
        public void La_transaccion_verifica_el_token_una_vez_aunque_reintente()
        {
            // La conexion falsa no admite transacciones: cada intento falla al empezarla.
            var politica = new PoliticaReintento { MaxIntentos = 3, EsTransitorio = _ => true, RetardoBase = TimeSpan.Zero };
            Assert.Throws<ReintentosAgotadosException>(() =>
                Cliente().EnTransaccionConToken("bueno", "lectura", Ttl, (s, tx) => 1, politica));
            Assert.Equal(3, _eventos.Eventos().Count(e => e.Accion == "ABRIR_SESION"));
            Assert.Equal(1, _verificaciones);
        }

        [Fact]
        public void El_rol_en_una_fuente_no_da_acceso_a_otra()
        {
            ClienteGo go = Cliente();
            Assert.Throws<AccesoDenegadoException>(() => go.AbrirSesionConToken("bueno", "rrhh", "lectura", Ttl));
            Assert.Equal("rrhh:lectura", _eventos.Eventos().Last().Recurso);
            _roles = new HashSet<string> { "rrhh:lectura" };
            Assert.Throws<AccesoDenegadoException>(() => go.AbrirSesionConToken("bueno", "lectura", Ttl));
            Assert.Throws<AccesoDenegadoException>(() => go.AbrirSesionConToken("bueno", "ventas", "lectura", Ttl));
            Assert.Throws<ArgumentException>(() => go.AbrirSesionConToken("bueno", "RRHH:x", "lectura", Ttl));
            Assert.Null(_fuente.Ultima);
            go.AbrirSesionConToken("bueno", "rrhh", "lectura", Ttl).Dispose();
            Assert.Equal(("rrhh", "lectura"), (_fuente.UltimaConcesion.Fuente, _fuente.UltimaConcesion.Rol));
        }

        [Fact]
        public void La_fuente_llega_a_la_concesion_por_todos_los_caminos()
        {
            // La conexion falsa no admite transacciones: se comprueba la concesion con la que se pidio.
            var politica = new PoliticaReintento { MaxIntentos = 1, EsTransitorio = _ => true, RetardoBase = TimeSpan.Zero };
            ClienteGo go = Cliente(false);
            using (SesionGo s = go.AbrirSesion("empresa-a", "rrhh", "lectura", "ana", Ttl))
            {
                Assert.Equal("rrhh", go.Resolver(s.Token).Fuente);
            }
            Assert.Throws<ReintentosAgotadosException>(() => go.EnTransaccion("empresa-a", "ventas", "lectura", "ana", Ttl, (s, tx) => 1, politica));
            Assert.Equal("ventas", _fuente.UltimaConcesion.Fuente);
            Assert.Throws<ReintentosAgotadosException>(() => go.EnTransaccion("empresa-a", "stock", "lectura", "ana", Ttl, (s, tx) => { }, politica));
            Assert.Equal("stock", _fuente.UltimaConcesion.Fuente);
            go.AbrirSesion("empresa-a", "lectura", "ana", Ttl).Dispose();
            Assert.Equal("principal", _fuente.UltimaConcesion.Fuente);
            _roles = new HashSet<string> { "bi:lectura" };
            Assert.Throws<ReintentosAgotadosException>(() => Cliente().EnTransaccionConToken("bueno", "bi", "lectura", Ttl, (s, tx) => 1, politica));
            Assert.Equal("bi", _fuente.UltimaConcesion.Fuente);
        }
    }
}
