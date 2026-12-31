using System;
using System.Data.Common;
using System.Diagnostics;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;

namespace Jofrantoba.Go.Observabilidad
{
    /// <summary>Publica cada pedido de credencial al gestor de secretos, con el motor y la duracion.</summary>
    public sealed class ProveedorCredencialConTelemetria : IProveedorCredencial
    {
        private readonly IProveedorCredencial _real;
        private readonly IPublicadorTelemetria _telemetria;

        public ProveedorCredencialConTelemetria(IProveedorCredencial real, IPublicadorTelemetria telemetria)
        {
            _real = real;
            _telemetria = telemetria;
        }

        public System.Collections.Generic.IReadOnlyList<string> ProblemasProduccion() => _real.ProblemasProduccion();

        public CredencialEfimera Obtener(Descriptor d)
        {
            long inicio = Stopwatch.GetTimestamp();
            Resultado r = Resultado.FailClosed;
            try
            {
                CredencialEfimera c = _real.Obtener(d);
                r = Resultado.Ok;
                return c;
            }
            finally
            {
                _telemetria.Anotar(d.Empresa, Fuentes.RolCalificado(d.Fuente, d.Rol), Operacion.EmitirCredencial, r, d.Motor, inicio);
            }
        }
    }

    /// <summary>
    /// Publica cada vez que se pone la identidad del usuario final en una conexion. Es un evento por
    /// prestamo: con mucho trafico conviene muestrear en el Collector.
    /// </summary>
    public sealed class PropagadorIdentidadConTelemetria : IPropagadorIdentidad
    {
        private readonly IPropagadorIdentidad _real;
        private readonly IPublicadorTelemetria _telemetria;
        private readonly string? _motor;

        public PropagadorIdentidadConTelemetria(IPropagadorIdentidad real, IPublicadorTelemetria telemetria)
            : this(real, telemetria, null) { }

        private PropagadorIdentidadConTelemetria(IPropagadorIdentidad real, IPublicadorTelemetria telemetria, string? motor)
        {
            _real = real;
            _telemetria = telemetria;
            _motor = motor;
        }

        public DbConnection Aplicar(DbConnection conexion, Concesion c)
        {
            long inicio = Stopwatch.GetTimestamp();
            Resultado r = Resultado.FailClosed;
            try
            {
                DbConnection lista = _real.Aplicar(conexion, c);
                r = Resultado.Ok;
                return lista;
            }
            finally
            {
                _telemetria.Anotar(c.Empresa, c.RolCalificado, Operacion.PropagarIdentidad, r, _motor, inicio);
            }
        }

        public void Revertir(DbConnection conexion) => _real.Revertir(conexion);

        public IPropagadorIdentidad ParaMotor(string motor) =>
            new PropagadorIdentidadConTelemetria(_real.ParaMotor(motor), _telemetria, motor);
    }
}
