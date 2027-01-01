using System;
using System.Data.Common;
using System.Diagnostics;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Proceso;

namespace Jofrantoba.Go.Sdk
{
    /// <summary>
    /// Sesion de acceso abierta por <see cref="ClienteGo"/>: envuelve la conexion ya resuelta
    /// (con identidad propagada) y el token opaco. Al disponerse <b>devuelve</b> la conexion
    /// (al pool) y audita el cierre. La app opera sobre <see cref="Conexion"/> sin ver secretos.
    /// </summary>
    public sealed class SesionGo : IDisposable
    {
        private readonly AutorizarOperacion? _autorizador;
        private readonly ProcesoAuditoria? _auditoria;
        private readonly Action<SesionGo> _alCerrar;
        private readonly Autorizacion? _alAbrir;      // null: sin gobierno
        private readonly Func<Autorizacion?>? _actual; // null: sin gobierno
        private bool _cerrada;
        private volatile bool _cortada;
        private volatile bool _corteConfirmado;

        internal SesionGo(
            string token,
            Concesion concesion,
            DbConnection conexion,
            AutorizarOperacion? autorizador,
            ProcesoAuditoria? auditoria,
            Action<SesionGo> alCerrar,
            Autorizacion? alAbrir,
            Func<Autorizacion?>? actual)
        {
            _alAbrir = alAbrir;
            _actual = actual;
            _alCerrar = alCerrar;
            Token = token;
            Concesion = concesion;
            Conexion = conexion;
            _autorizador = autorizador;
            _auditoria = auditoria;
        }

        /// <summary>Token opaco de la concesion (no es la llave; no viaja en claro).</summary>
        public string Token { get; }

        /// <summary>Concesion resuelta (sin secretos).</summary>
        public Concesion Concesion { get; }

        /// <summary>Conexion de BD con la identidad del usuario final ya aplicada.</summary>
        public DbConnection Conexion { get; }

        /// <summary>Default-deny (T3): ¿la politica permite esta operacion para la concesion?</summary>
        public bool Permite(string operacion)
        {
            ExigirAutorizador();
            return Vigente && _autorizador!.Permite(Concesion, operacion);
        }

        /// <summary>Default-deny (T3): exige la operacion o falla (auditando la negacion).</summary>
        public void Exigir(string operacion)
        {
            ExigirAutorizador();
            if (!Vigente)
            {
                throw new AccesoDenegadoException("la sesion vencio o fue revocada");
            }
            _autorizador!.Exigir(Concesion, operacion);
        }

        private bool Vigente => !_cortada && Concesion.ExpiraEn > DateTimeOffset.UtcNow;

        /// <summary>
        /// Lo que respaldo la apertura sigue en pie: misma concesion, misma base y ninguna operacion retirada. Recortar la
        /// politica corta la sesion, porque pudo decidir que hacer con la anterior; ampliarla no.
        /// </summary>
        internal bool Autorizada => _actual is null || (_actual() is { } a && a.Concesion == _alAbrir!.Concesion
            && a.Fuente == _alAbrir.Fuente && _alAbrir.Operaciones.IsSubsetOf(a.Operaciones));

        /// <summary>
        /// Le quita la conexion a la aplicacion aunque la este usando: su proxima operacion falla. El corte niega nuevos
        /// usos de inmediato, pero la sesion <b>no sale de la vigilancia</b> hasta que el cierre fisico de la conexion se
        /// confirma: si el corte falla (red caida, etc.) se reintenta en el siguiente ciclo. Es idempotente: una vez
        /// confirmado el corte, no vuelve a cortar ni a auditar.
        /// </summary>
        internal void Cortar(string motivo)
        {
            _cortada = true; // niega nuevos usos ya mismo (CUT_PENDING), aunque el cierre fisico aun no se logre
            if (_corteConfirmado)
            {
                return; // ya se cerro fisicamente: no repetir corte ni auditoria
            }
            try
            {
                if (Conexion is IConexionCortable c)
                {
                    c.Cortar();
                }
                else
                {
                    Conexion.Dispose();
                }
            }
            catch (Exception e)
            {
                // Sigue en el conjunto de abiertas: el proximo ciclo de vigilancia reintentara el corte.
                Trace.TraceWarning("no se pudo cortar una sesion (se reintentara): " + motivo + " - " + e.Message);
                return;
            }
            _corteConfirmado = true;
            _alCerrar(this); // recien con el cierre fisico confirmado la sesion deja de vigilarse
            Auditar("SESION_CORTADA:" + motivo, Concesion.RolCalificado);
        }

        /// <summary>Registra un evento de auditoria atribuido al usuario final (cadena HMAC).</summary>
        public void Auditar(string accion, string recurso) =>
            _auditoria?.Registrar(Concesion.Empresa, Concesion.UsuarioFinal, accion, recurso);

        private void ExigirAutorizador()
        {
            if (_autorizador is null)
            {
                throw new InvalidOperationException("autorizador no configurado en el ClienteGo");
            }
        }

        public void Dispose()
        {
            if (_cerrada)
            {
                return;
            }
            _cerrada = true;
            _alCerrar(this);
            Conexion.Dispose(); // devuelve la conexion al pool (no la cierra fisicamente)
            _auditoria?.Registrar(Concesion.Empresa, Concesion.UsuarioFinal, "CERRAR_SESION", Concesion.RolCalificado);
        }
    }
}
