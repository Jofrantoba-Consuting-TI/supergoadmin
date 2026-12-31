using System;
using System.Collections.Generic;
using System.Data.Common;
using System.Linq;
using System.Text;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Jofrantoba.Go.ControlPlane.Proceso;
using Xunit;

namespace Jofrantoba.Go.Sdk.Tests
{
    /// <summary>Que publica la fachada en cada desenlace (ADR-019).</summary>
    public class TelemetriaTests : IPublicadorTelemetria, IVerificadorIdentidad, IFuenteDatosMultiTenant
    {
        private sealed class SinCupo : Exception, ICupoAgotado { }

        private static readonly TimeSpan Ttl = TimeSpan.FromMinutes(5);
        private static readonly byte[] K = Encoding.UTF8.GetBytes("clave-lab-de-32-bytes-xxxxxxxxxx");

        private readonly List<EventoTelemetria> _eventos = new();
        private readonly IFuenteDatosMultiTenant _real = new FakeFuente();
        private Exception? _falla;
        private bool _publicadorRoto;
        private DateTimeOffset _expira = DateTimeOffset.UtcNow.AddHours(1);

        public void Publicar(EventoTelemetria e)
        {
            if (_publicadorRoto) { throw new InvalidOperationException("sin telemetria"); }
            _eventos.Add(e);
        }

        public DbConnection GetConnection(Concesion c) => _falla is null ? _real.GetConnection(c) : throw _falla;

        public IdentidadVerificada Verificar(string token) => token == "bueno"
            ? new IdentidadVerificada("ana", "empresa-a", new HashSet<string> { "lectura", "rrhh:lectura" }, DateTimeOffset.UtcNow.AddSeconds(-10), _expira)
            : throw new IdentidadRechazadaException("no");

        private ClienteGo Cliente()
        {
            var revocaciones = new ListaRevocacionEnMemoria();
            return ClienteGo.Crear()
                .Concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K), revocaciones))
                .Fuente(this).Revocador(new RevocarAcceso(revocaciones)).Verificador(this).Telemetria(this).Construir();
        }

        private string[] Vistos()
        {
            string[] v = _eventos.Select(e => $"{e.Empresa} {e.Rol} {AtributoTelemetria.Nombre(e.Operacion)} {AtributoTelemetria.Nombre(e.Resultado)}").ToArray();
            _eventos.Clear();
            return v;
        }

        [Fact]
        public void Publica_cada_paso_y_por_que_no_se_abrio()
        {
            ClienteGo go = Cliente();
            string token;
            using (SesionGo s = go.AbrirSesionConToken("bueno", "rrhh", "lectura", Ttl)) { token = s.Token; }
            Assert.Equal(new[] { "empresa-a rrhh:lectura resolver_concesion ok", "empresa-a rrhh:lectura abrir_pool ok" }, Vistos());

            Assert.Throws<IdentidadRechazadaException>(() => go.AbrirSesionConToken("malo", "lectura", Ttl));
            Assert.Throws<AccesoDenegadoException>(() => go.AbrirSesionConToken("bueno", "admin", Ttl));
            Assert.Equal(new[] { "desconocida lectura resolver_concesion denegado", "empresa-a admin resolver_concesion denegado" }, Vistos());

            _falla = new SinCupo();
            Assert.Throws<SinCupo>(() => go.AbrirSesionConToken("bueno", "lectura", Ttl));
            _falla = new TimeoutException();
            Assert.Throws<TimeoutException>(() => go.AbrirSesionConToken("bueno", "lectura", Ttl));
            Assert.Equal(new[]
            {
                "empresa-a lectura resolver_concesion ok", "empresa-a lectura cupo denegado",
                "empresa-a lectura resolver_concesion ok", "empresa-a lectura abrir_pool fail_closed"
            }, Vistos());

            Assert.NotNull(go.Resolver(token));
            go.RevocarUsuario("empresa-a", "ana");
            Assert.Null(go.Resolver(token));
            Assert.Throws<AccesoDenegadoException>(() => go.AbrirSesionConToken("bueno", "lectura", Ttl)); // revocado
            _expira = DateTimeOffset.UtcNow.AddSeconds(-1);
            Assert.Equal(new[]
            {
                "empresa-a rrhh:lectura resolver_concesion ok", "empresa-a  revocar ok", "desconocida  resolver_concesion denegado",
                "empresa-a lectura resolver_concesion denegado"
            }, Vistos());
            Assert.Throws<IdentidadRechazadaException>(() => Cliente().AbrirSesionConToken("bueno", "lectura", Ttl)); // vencido
            Assert.Equal(new[] { "empresa-a lectura resolver_concesion denegado" }, Vistos());
        }

        [Fact]
        public void Si_falla_la_telemetria_la_sesion_se_abre_igual()
        {
            _publicadorRoto = true;
            ClienteGo go = Cliente();
            using SesionGo s = go.AbrirSesionConToken("bueno", "lectura", Ttl);
            Assert.NotNull(go.Resolver(s.Token));
            Assert.Throws<IdentidadRechazadaException>(() => go.AbrirSesionConToken("malo", "lectura", Ttl)); // el error original
        }
    }
}
