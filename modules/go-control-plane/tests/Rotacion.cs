using System;
using System.Collections.Generic;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Jofrantoba.Go.ControlPlane.Proceso;
using Xunit;

namespace Jofrantoba.Go.ControlPlane.Tests
{
    /// <summary>Decisiones de la rotacion, sin infraestructura. Paridad con RotarCredencialesTest.</summary>
    public class RotacionTests : IRepositorioDescriptor, IRevocadorCredencial, ITerminadorSesiones
    {
        private readonly RegistroGeneracionEnMemoria _registro = new();
        private readonly List<string> _orden = new();
        private readonly Dictionary<string, int> _sesiones = new();
        private bool _inmortales;

        Descriptor? IRepositorioDescriptor.Buscar(string empresa, string rol) =>
            empresa == "e" ? new Descriptor("d", "e", "r", "POSTGRESQL", "h", 1, "bd", "SET_ROLE", "x") : null;
        void IRevocadorCredencial.Revocar(string leaseId) => _orden.Add("revocar " + leaseId);
        public int Terminar(Descriptor d, string u)
        {
            _orden.Add("terminar " + u);
            if (!_inmortales) lock (_sesiones) { _sesiones.Remove(u); }
            return Contar(d, u);
        }
        public int Contar(Descriptor d, string u) { lock (_sesiones) { return _sesiones.GetValueOrDefault(u); } }
        public int TerminarHuerfanas(Descriptor d) => 0;

        private RotarCredenciales Rotacion(TimeSpan? limite) => new(_registro, this, this, this, null, limite);

        private CredencialEnUso Abierta(string u, string lease)
        {
            var uso = new CredencialEnUso("id-" + u, "e", "r", _registro.Actual("e", "r"), u, lease, "rep");
            Assert.True(_registro.Registrar(uso));
            _sesiones[u] = 1;
            return uso;
        }

        [Fact]
        public void Espera_el_drenaje_y_no_corta_lo_que_se_devuelve_a_tiempo()
        {
            CredencialEnUso u = Abierta("u1", "l1");
            using var t = new Timer(_ => { lock (_sesiones) { _sesiones.Remove("u1"); } _registro.Retirar(u); }, null, 300, -1);
            ResultadoRotacion r = Rotacion(TimeSpan.FromSeconds(10)).Rotar("e", "r");
            Assert.True(r.Completa, r.ToString());
            Assert.Equal((1, 0), (r.Previas, r.Forzadas));
            Assert.Empty(_orden);
        }

        [Fact]
        public void Vencido_el_limite_corta_la_sesion_antes_de_revocar()
        {
            Abierta("u1", "l1");
            ResultadoRotacion r = Rotacion(TimeSpan.FromMilliseconds(200)).Rotar("e", "r");
            Assert.True(r.Completa, r.ToString());
            Assert.Equal(new[] { "terminar u1", "revocar l1" }, _orden);
        }

        [Fact]
        public void Si_la_base_cambio_de_servidor_no_da_por_cerrada_la_conexion_anterior()
        {
            var vieja = new CredencialEnUso("1", "e", "r", 0, "u1", "l1", "rep", "POSTGRESQL://anterior:1/bd");
            Assert.True(_registro.Registrar(vieja));
            ResultadoRotacion r = Rotacion(TimeSpan.Zero).Rotar("e", "r");
            Assert.False(r.Completa, r.ToString());
            Assert.Equal(1, r.Restantes);
            Assert.Contains("anterior", r.Errores[0]);
            Assert.Empty(_orden); // ni corta en la base nueva ni revoca
            Assert.Equal(new[] { vieja }, _registro.Anteriores("e", "r", r.Generacion));

            Assert.True(_registro.Registrar(new CredencialEnUso("2", "e", "r", r.Generacion, "u2", "l2", "rep", "POSTGRESQL://h:1/bd")));
            _registro.Retirar(vieja);
            Assert.True(Rotacion(TimeSpan.Zero).Rotar("e", "r").Completa);
            Assert.Equal(new[] { "terminar u2", "revocar l2" }, _orden);
        }

        [Fact]
        public void La_emergencia_no_espera()
        {
            Abierta("u1", "l1");
            var t = Task.Run(() => Rotacion(TimeSpan.FromMinutes(5)).RotarEmergencia("e", "r"));
            Assert.True(t.Wait(TimeSpan.FromSeconds(5)) && t.Result.Completa);
        }

        [Fact]
        public void Si_queda_una_sesion_viva_no_es_completa_y_la_siguiente_la_reintenta()
        {
            Abierta("u1", "l1");
            _inmortales = true;
            Assert.False(Rotacion(TimeSpan.Zero).Rotar("e", "r").Completa);
            _inmortales = false;
            Assert.True(Rotacion(TimeSpan.Zero).Rotar("e", "r").Completa);
        }

        [Fact]
        public void No_corta_un_usuario_estatico_compartido_y_lo_informa()
        {
            Abierta("compartido", "");
            Assert.False(Rotacion(TimeSpan.Zero).Rotar("e", "r").Completa);
            Assert.Empty(_orden);
        }

        [Fact]
        public void Sin_forzar_vuelve_enseguida_sin_cortar_y_despues_se_puede_forzar()
        {
            CredencialEnUso u1 = Abierta("u1", "l1");
            Abierta("u2", "l2");
            RotarCredenciales rot = Rotacion(null); // null: la politica por defecto es no forzar
            ResultadoRotacion r = rot.Rotar("e", "r");
            Assert.True(r.EnDrenaje && !r.Completa, r.ToString());
            Assert.Equal(2, r.Restantes); // cada conexion se cuenta una vez
            Assert.Empty(_orden);
            Assert.Equal(0, _registro.CierreExigido("e", "r"));

            _sesiones.Remove("u1"); // una termina sola
            _registro.Retirar(u1);
            Assert.Equal(1, rot.Estado("e", "r").Restantes);

            ResultadoRotacion f = rot.ForzarCierre("e", "r");
            Assert.True(f.Completa, f.ToString());
            Assert.Equal((1, r.Generacion), (f.Forzadas, f.Generacion)); // no abre otra generacion
            Assert.Equal(new[] { "terminar u2", "revocar l2" }, _orden);
            Assert.Equal(r.Generacion, _registro.CierreExigido("e", "r"));
            Assert.True(rot.Estado("e", "r").Completa);
        }

        [Fact]
        public void Forzar_no_toca_las_conexiones_vigentes()
        {
            Abierta("vigente", "l1");
            Assert.True(Rotacion(null).ForzarCierre("e", "r").Completa);
            Assert.Empty(_orden);
            Assert.Equal(1, _sesiones["vigente"]);
        }

        [Fact]
        public void El_limite_se_puede_elegir_en_cada_rotacion()
        {
            Abierta("u1", "l1");
            Assert.Equal(1, Rotacion(null).Rotar("e", "r", TimeSpan.FromMilliseconds(100)).Forzadas);
        }

        [Fact]
        public void Una_estatica_la_cierra_su_replica_al_recibir_la_orden()
        {
            CredencialEnUso u = Abierta("compartido", "");
            Task replica = Task.Run(() =>
            {
                while (_registro.CierreExigido("e", "r") <= u.Generacion) Thread.Sleep(5);
                _registro.Retirar(u);
            });
            ResultadoRotacion r = Rotacion(TimeSpan.Zero).Rotar("e", "r");
            Assert.True(r.Completa && replica.Wait(1000), r.ToString());
            Assert.Equal(1, r.Forzadas);
            Assert.Empty(_orden);
        }

        [Fact]
        public void Tras_avanzar_no_entra_una_credencial_anterior_y_sin_descriptor_no_rota()
        {
            _registro.Avanzar("e", "r");
            Assert.False(_registro.Registrar(new CredencialEnUso("x", "e", "r", 0, "u", "l", "rep")));
            Assert.Throws<DescriptorNoEncontradoException>(() => Rotacion(TimeSpan.Zero).Rotar("otra", "r"));
            Assert.Equal(0, _registro.Actual("otra", "r"));
        }

        [Fact]
        public void La_programada_repite_y_dos_replicas_no_rotan_a_la_vez()
        {
            int n = 0;
            using var dos = new CountdownEvent(2);
            void Aviso(ResultadoRotacion? r, Exception? e)
            {
                if (Interlocked.Increment(ref n) <= 2) dos.Signal();
                throw new InvalidOperationException("un aviso que falla no detiene la programacion");
            }
            var reloj = System.Diagnostics.Stopwatch.StartNew();
            using (var a = new ProgramadorRotacion(Rotacion(TimeSpan.Zero), _registro, Aviso))
            using (var b = new ProgramadorRotacion(Rotacion(TimeSpan.Zero), _registro, Aviso))
            {
                a.Programar("e", "r", TimeSpan.FromMilliseconds(500));
                b.Programar("e", "r", TimeSpan.FromMilliseconds(500));
                Assert.True(dos.Wait(TimeSpan.FromSeconds(10)));
            }
            Assert.True(n <= reloj.ElapsedMilliseconds / 400 + 1, $"{n} rotaciones en {reloj.ElapsedMilliseconds} ms");
        }
    }
}
