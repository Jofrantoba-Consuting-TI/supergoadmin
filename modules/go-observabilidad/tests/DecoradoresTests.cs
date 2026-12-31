using System;
using System.Collections.Generic;
using System.Data.Common;
using System.Linq;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.Observabilidad;
using Xunit;

namespace Jofrantoba.Go.Observabilidad.Tests
{
    public class DecoradoresTests : IPublicadorTelemetria, IProveedorCredencial, IPropagadorIdentidad
    {
        private static readonly Descriptor D = new("d", "empresa-a", "lectura", "MYSQL", "h", 1, "b", "SET_ROLE", "ref", "rrhh");
        private static readonly Concesion C = new("c", "empresa-a", "lectura", "ana", DateTimeOffset.UtcNow, DateTimeOffset.UtcNow.AddMinutes(1), "rrhh");

        private readonly List<EventoTelemetria> _eventos = new();
        private bool _publicadorRoto, _realRoto;

        public void Publicar(EventoTelemetria e)
        {
            if (_publicadorRoto) { throw new InvalidOperationException("sin telemetria"); }
            _eventos.Add(e);
        }

        public CredencialEfimera Obtener(Descriptor d) => _realRoto ? throw new TimeoutException()
            : new CredencialEfimera("u", "s".ToCharArray(), "", DateTimeOffset.UtcNow);

        public DbConnection Aplicar(DbConnection c, Concesion q) => _realRoto ? throw new TimeoutException() : c;
        public void Revertir(DbConnection c) { }

        private (IProveedorCredencial, IPropagadorIdentidad) Decorados() =>
            (new ProveedorCredencialConTelemetria(this, this),
                ((IPropagadorIdentidad)new PropagadorIdentidadConTelemetria(this, this)).ParaMotor("MYSQL"));

        [Fact]
        public void Publican_operacion_motor_y_rol_de_la_fuente()
        {
            (IProveedorCredencial cred, IPropagadorIdentidad prop) = Decorados();
            cred.Obtener(D);
            prop.Aplicar(null!, C);
            Assert.Equal(new[] { Operacion.EmitirCredencial, Operacion.PropagarIdentidad }, _eventos.Select(e => e.Operacion));
            Assert.All(_eventos, e => Assert.Equal(("empresa-a", "rrhh:lectura", "MYSQL", Resultado.Ok), (e.Empresa, e.Rol, e.Motor, e.Resultado)));
        }

        [Fact]
        public void Una_falla_se_publica_como_fail_closed_y_se_propaga()
        {
            _realRoto = true;
            (IProveedorCredencial cred, IPropagadorIdentidad prop) = Decorados();
            Assert.Throws<TimeoutException>(() => cred.Obtener(D));
            Assert.Throws<TimeoutException>(() => prop.Aplicar(null!, C));
            Assert.All(_eventos, e => Assert.Equal(Resultado.FailClosed, e.Resultado));
            Assert.Equal(2, _eventos.Count);
        }

        [Fact]
        public void Si_falla_la_telemetria_la_operacion_sigue()
        {
            _publicadorRoto = true;
            (IProveedorCredencial cred, IPropagadorIdentidad prop) = Decorados();
            Assert.Equal("u", cred.Obtener(D).Usuario);
            prop.Aplicar(null!, C);
        }
    }
}
