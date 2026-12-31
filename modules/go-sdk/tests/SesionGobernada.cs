#nullable disable
using System;
using System.Collections.Generic;
using System.Linq;
using System.Text;
using System.Threading;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Jofrantoba.Go.ControlPlane.Proceso;
using Xunit;

namespace Jofrantoba.Go.Sdk.Tests
{
    /// <summary>Lo que el SDK hace con la respuesta del plano de control. Paridad con SesionGobernadaTest de Java.</summary>
    public class SesionGobernadaTests : IClienteGobierno
    {
        private static readonly byte[] K = Encoding.UTF8.GetBytes("clave-lab-de-32-bytes-xxxxxxxxxx");
        private static readonly TimeSpan Ttl = TimeSpan.FromMinutes(15);

        private readonly FakeFuente _fuente = new();
        private int _consultas;
        private volatile bool _caido;
        private volatile string _base = "bd-7";
        private DateTimeOffset _concesionExpira = DateTimeOffset.UtcNow.AddHours(1);
        private TimeSpan _vigencia = TimeSpan.FromMinutes(1);

        public IReadOnlyList<Autorizacion> Autorizar(IReadOnlyList<AmbitoAcceso> l)
        {
            Interlocked.Increment(ref _consultas);
            return _caido ? throw new InvalidOperationException("sin plano de control")
                : l.Select(a => new Autorizacion("g1", "app/api", "prod", _base, new HashSet<string> { "VER" }, 1, _concesionExpira, _vigencia)).ToArray();
        }

        private ClienteGo.Builder Constructor() => ClienteGo.Crear().Fuente(_fuente)
            .Concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K), new ListaRevocacionEnMemoria()))
            .VigilarSesiones(TimeSpan.FromMilliseconds(50)).Gobierno(this);

        private static SesionGo Abrir(ClienteGo go) => go.AbrirSesion("e", "pagos", "lectura", "ana", Ttl);

        [Fact]
        public void Usa_la_base_que_indica_el_plano_de_control_y_no_dura_mas_que_la_concesion()
        {
            _concesionExpira = DateTimeOffset.UtcNow.AddSeconds(60);
            using (ClienteGo go = Constructor().Construir())
            using (SesionGo s = Abrir(go))
            {
                Assert.Equal("bd-7", s.Concesion.Fuente);
                Assert.True(s.Concesion.ExpiraEn <= _concesionExpira.AddSeconds(1));
                Assert.True(s.Permite("VER"));
                Assert.False(s.Permite("BORRAR"));
            }
            _concesionExpira = DateTimeOffset.UtcNow.AddSeconds(-1);
            using ClienteGo vencida = Constructor().Construir();
            Assert.Throws<AccesoDenegadoException>(() => Abrir(vencida));
        }

        [Fact]
        public void Abrir_no_pregunta_cada_vez()
        {
            using ClienteGo go = Constructor().VigilarSesiones(TimeSpan.FromMinutes(1)).Construir();
            for (int i = 0; i < 20; i++) { Abrir(go).Dispose(); }
            Assert.Equal(1, _consultas);
        }

        [Fact]
        public void Sin_respuesta_sirve_hasta_vencer_y_no_mas()
        {
            _vigencia = TimeSpan.FromMilliseconds(1500);
            using ClienteGo go = Constructor().Construir();
            SesionGo s = Abrir(go);
            _caido = true;
            Thread.Sleep(300);
            Assert.True(s.Permite("VER"));
            Thread.Sleep(1700);
            Assert.False(s.Permite("VER"));
            Assert.Throws<InvalidOperationException>(() => Abrir(go)); // no saber no es una negativa
        }

        [Fact]
        public void Si_cambia_la_base_se_corta_la_sesion()
        {
            using ClienteGo go = Constructor().Construir();
            SesionGo s = Abrir(go);
            _base = "bd-8";
            Thread.Sleep(500);
            Assert.False(s.Permite("VER"));
            using SesionGo t = Abrir(go);
            Assert.Equal("bd-8", t.Concesion.Fuente);
        }

        [Fact]
        public void La_politica_tiene_un_solo_origen()
        {
            Assert.Throws<InvalidOperationException>(() =>
                Constructor().Autorizador(new AutorizarOperacion(new RepositorioPoliticaEnMemoria())).Construir());
            using ClienteGo go = ClienteGo.Crear().Fuente(_fuente)
                .Concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K))).Construir();
            Assert.Throws<InvalidOperationException>(() => go.AbrirSesionMaquina("e", "pagos", "lectura", Ttl));
        }
    }
}
