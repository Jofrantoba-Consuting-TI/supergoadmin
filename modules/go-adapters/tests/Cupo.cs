#nullable disable
using System;
using System.Data.Common;
using System.Threading;
using System.Threading.Tasks;
using Jofrantoba.Go.Adapters.Cupo;
using Jofrantoba.Go.Adapters.Jdbc;
using Jofrantoba.Go.Contracts.Dto;
using Xunit;

namespace Jofrantoba.Go.Adapters.Tests
{
    /// <summary>CR-G3-9 - Reglas del cupo en memoria. Paridad con CupoTest de Java.</summary>
    public class CupoTests
    {
        [Fact]
        public void Respeta_el_limite_y_libera() => ReglasCupo.RespetaElLimiteYLibera(new ControlCuposEnMemoria(3), "e", 0);

        [Fact]
        public void Reparte_entre_participantes() => ReglasCupo.ReparteEntreParticipantes(new ControlCuposEnMemoria(4), "e");

        [Fact]
        public void Renovar_vuelve_a_anotar_lo_perdido_y_avisa_del_exceso()
        {
            var cupos = new ControlCuposEnMemoria(1);
            Assert.False(cupos.Renovar("e", "a", new[] { "1" }));
            Assert.True(cupos.Renovar("e", "b", new[] { "2" }));
            Assert.True(cupos.Ceder("e", "b", "2", false, false));  // con exceso se cierra aunque nadie espere
            Assert.False(cupos.Ceder("e", "a", "1", false, false)); // ya no hay exceso
        }

        [Fact]
        public void Es_atomico_bajo_concurrencia()
        {
            var cupos = new ControlCuposEnMemoria(5);
            int concedidos = 0;
            Parallel.For(0, 200, i => { if (cupos.Adquirir("e", "a", "p" + i)) Interlocked.Increment(ref concedidos); });
            Assert.Equal(5, concedidos);
        }

        [Fact]
        public void Argumentos_invalidos_se_rechazan()
        {
            Assert.Throws<ArgumentException>(() => new ControlCuposEnMemoria(0));
            Assert.Throws<ArgumentException>(() => new ControlCuposValkey(null, 0, "go:"));
            Assert.Throws<ArgumentException>(() => new ControlCuposValkey(null, 1, "go:", TimeSpan.FromMilliseconds(10)));
        }

        private static Concesion C()
        {
            var n = DateTimeOffset.UtcNow;
            return new Concesion("id", "e", "lectura", "ana@e", n, n.AddMinutes(15));
        }

        private static FuenteDatosMultiTenantPool Fuente(IControlCupos cupos, double espera, AbridorConexionFisica abridor = null) =>
            new(new FakeRepo(new Descriptor("d", "e", "lectura", "POSTGRESQL", "h", 1, "b", "SET_ROLE", "x")),
                new FakeProveedor(), new FakePropagador(), 10,
                abridor ?? ((_, _, _) => new FakeConexion { ConnectionString = "Pooling=false" }),
                null, new OpcionesCupo(cupos, TimeSpan.FromSeconds(espera)));

        [Fact]
        public void La_ociosa_sigue_contando_y_se_devuelve_al_cerrar_el_pool()
        {
            var cupos = new ControlCuposEnMemoria(2);
            using (var f = Fuente(cupos, 0.3))
            {
                f.GetConnection(C()).Dispose();
                Assert.Equal(1, cupos.EnUso("e"));
                using var a = f.GetConnection(C()); // reutiliza la ociosa
                Assert.Equal(1, cupos.EnUso("e"));
                using var b = f.GetConnection(C());
                Assert.Throws<CupoAgotadoException>(() => f.GetConnection(C()));
            }
            Assert.Equal(0, cupos.EnUso("e"));
        }

        [Fact]
        public void Una_replica_nueva_recibe_la_ociosa_de_otra()
        {
            var cupos = new ControlCuposEnMemoria(1);
            using var a = Fuente(cupos, 1);
            using var b = Fuente(cupos, 5);
            a.GetConnection(C()).Dispose();
            using var c = b.GetConnection(C());
            Assert.Equal(1, cupos.EnUso("e"));
        }

        [Fact]
        public void Una_apertura_lenta_no_consume_el_turno()
        {
            var cupos = new ControlCuposEnMemoria(1);
            using var f = Fuente(cupos, 5, (_, _, _) =>
            {
                Thread.Sleep(1200);
                return new FakeConexion { ConnectionString = "Pooling=false" };
            });
            using var espera = new Timer(_ => cupos.Adquirir("e", "otro", "x"), null, 0, 50); // siempre hay quien espera
            DbConnection a = f.GetConnection(C());
            Thread.Sleep(400); // el pulso ya vio que otro espera
            a.Dispose();
            Assert.Equal(1, cupos.EnUso("e"));
            using var b = f.GetConnection(C()); // sigue siendo la misma: no tuvo que abrir otra
            Thread.Sleep(1100);
            b.Dispose(); // turno cumplido: la cede
            Thread.Sleep(200);
            Assert.False(cupos.Adquirir("e", "tercero", "y")); // la tomo el que esperaba
        }

        [Fact]
        public void No_fuga_el_permiso_si_falla_abrir()
        {
            var cupos = new ControlCuposEnMemoria(1);
            using var f = Fuente(cupos, 1, (_, _, _) => throw new InvalidOperationException("BD caida"));
            Assert.Throws<InvalidOperationException>(() => f.GetConnection(C()));
            Assert.Equal(0, cupos.EnUso("e"));
        }

        [Fact]
        public void Exige_desactivar_el_pool_del_driver()
        {
            var cupos = new ControlCuposEnMemoria(1);
            using var f = Fuente(cupos, 1, (_, _, _) => new FakeConexion { ConnectionString = "Host=h" });
            Assert.Throws<InvalidOperationException>(() => f.GetConnection(C()));
            Assert.Equal(0, cupos.EnUso("e"));
        }
    }
}
