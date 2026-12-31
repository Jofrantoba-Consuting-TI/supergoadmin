using System;
using System.Collections.Generic;
using System.Threading;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Jofrantoba.Go.ControlPlane.Proceso;
using Xunit;

namespace Jofrantoba.Go.ControlPlane.Tests
{
    /// <summary>Varias bases por empresa: cada fuente tiene su identidad, sus permisos y su rotacion. Paridad con FuentesTest.</summary>
    public class FuentesTests : IRevocadorCredencial, ITerminadorSesiones
    {
        private static Descriptor DescriptorDe(string? fuente) =>
            new("d", "e", "r", "POSTGRESQL", "h", 1, "bd", "SET_ROLE", "x", fuente!);

        private sealed class Dos : IRepositorioDescriptor
        {
            public Descriptor? Buscar(string empresa, string rol) => DescriptorDe(null);
            public Descriptor? Buscar(string empresa, string fuente, string rol) => DescriptorDe(fuente);
        }

        private sealed class Viejo : IRepositorioDescriptor
        {
            public Descriptor? Buscar(string empresa, string rol) => DescriptorDe(null);
        }

        public void Revocar(string leaseId) { }
        public int Terminar(Descriptor d, string usuario) => 0;
        public int Contar(Descriptor d, string usuario) => 0;
        public int TerminarHuerfanas(Descriptor d) => 0;

        private static Concesion Con(string? fuente) =>
            new("c", "e", "r", "u", DateTimeOffset.UnixEpoch, DateTimeOffset.UnixEpoch, fuente!);

        [Fact]
        public void Sin_indicarla_es_la_principal_y_los_nombres_se_validan()
        {
            Assert.Equal("principal", new Concesion("c", "e", "r", "u", DateTimeOffset.UnixEpoch, DateTimeOffset.UnixEpoch).Fuente);
            Assert.Equal("principal", DescriptorDe(null).Fuente);
            foreach (string mala in new[] { "", "Ventas", "a:b", "a b", "a\n", "-a", new string('x', 64) })
            {
                Assert.Throws<ArgumentException>(() => DescriptorDe(mala));
            }
            Assert.Equal("lectura", Fuentes.RolCalificado("principal", "lectura"));
            Assert.Equal("rrhh:lectura", Fuentes.RolCalificado("rrhh", "lectura"));
        }

        [Fact]
        public void El_ambito_del_cupo_va_y_vuelve()
        {
            Assert.Equal("e", Fuentes.AmbitoCupo("e", "principal")); // la clave de siempre
            Assert.Equal(("e", "principal"), Fuentes.DeAmbitoCupo("e"));
            Assert.Equal("e:x\u001frrhh", Fuentes.AmbitoCupo("e:x", "rrhh")); // igual que en Java
            Assert.Equal(("e:x", "rrhh"), Fuentes.DeAmbitoCupo("e:x\u001frrhh"));
            Assert.Throws<ArgumentException>(() => Fuentes.AmbitoCupo("e\u001frrhh", "principal"));
        }

        [Fact]
        public void Quien_solo_conoce_la_principal_no_responde_por_otras()
        {
            IRepositorioDescriptor viejo = new Viejo();
            Assert.NotNull(viejo.Buscar("e", "principal", "r"));
            Assert.Null(viejo.Buscar("e", "rrhh", "r"));
        }

        [Fact]
        public void La_operacion_se_autoriza_por_fuente()
        {
            var autorizar = new AutorizarOperacion(new RepositorioPoliticaEnMemoria().Define("e", "r", "leer"));
            Assert.True(autorizar.Permite(Con(null), "leer"));
            Assert.False(autorizar.Permite(Con("rrhh"), "leer"));
        }

        [Fact]
        public void Rotar_una_fuente_no_afecta_a_las_demas()
        {
            var registro = new RegistroGeneracionEnMemoria();
            Assert.True(registro.Registrar(new CredencialEnUso("1", "e", "r", 0, "u1", "l1", "rep")));
            Assert.True(registro.Registrar(new CredencialEnUso("2", "e", "rrhh:r", 0, "u2", "l2", "rep")));
            var rotacion = new RotarCredenciales(registro, new Dos(), this, this, null, TimeSpan.Zero);

            Assert.Equal(1, rotacion.EnFuente("rrhh").Rotar("e", "r").Previas);

            Assert.Equal(0, registro.Actual("e", "r"));
            Assert.True(registro.Actual("e", "rrhh:r") > 0);
            Assert.Single(registro.Anteriores("e", "r", long.MaxValue));
            Assert.Empty(registro.Anteriores("e", "rrhh:r", long.MaxValue));
            var soloPrincipal = new RotarCredenciales(registro, new Viejo(), this, this, null, TimeSpan.Zero);
            Assert.Throws<DescriptorNoEncontradoException>(() => soloPrincipal.EnFuente("rrhh").Rotar("e", "r"));
        }

        [Fact]
        public void La_rotacion_programada_admite_la_fuente()
        {
            var registro = new RegistroGeneracionEnMemoria();
            var rotacion = new RotarCredenciales(registro, new Dos(), this, this, null, TimeSpan.Zero);
            using var hecha = new ManualResetEventSlim();
            using (var programador = new ProgramadorRotacion(rotacion, registro, (_, _) => hecha.Set()))
            {
                programador.Programar("e", "rrhh", "r", TimeSpan.FromMilliseconds(50));
                Assert.True(hecha.Wait(TimeSpan.FromSeconds(10)));
            }
            Assert.True(registro.Actual("e", "rrhh:r") > 0);
            Assert.Equal(0, registro.Actual("e", "r"));
        }

        [Fact]
        public void Cada_motor_usa_su_propagador()
        {
            var p = new PropagadorIdentidadMultimotor();
            Assert.IsType<PropagadorIdentidadPostgres>(p.ParaMotor("POSTGRESQL"));
            Assert.IsType<PropagadorIdentidadMysql>(p.ParaMotor("MYSQL"));
            Assert.Throws<ArgumentException>(() => p.ParaMotor("OTRO"));
            Assert.Throws<NotSupportedException>(() => p.Aplicar(null!, null!));
            Assert.Throws<NotSupportedException>(() => p.Revertir(null!));
            IPropagadorIdentidad solo = new PropagadorIdentidadPostgres();
            Assert.Same(solo, solo.ParaMotor("POSTGRESQL"));
        }
    }
}
