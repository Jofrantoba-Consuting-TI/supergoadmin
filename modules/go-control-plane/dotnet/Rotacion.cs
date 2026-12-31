using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Linq;
using System.Threading;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;

namespace Jofrantoba.Go.ControlPlane.Proceso
{
    /// <summary>
    /// Acta de una rotacion. <c>Forzadas</c>: las que no drenaron a tiempo; <c>Huerfanas</c>: sesiones
    /// sin usuario cortadas en la BD; <c>Restantes</c>: anteriores que siguen vivas.
    /// </summary>
    public sealed record ResultadoRotacion(
        long Generacion, int Previas, int Forzadas, int Huerfanas, int Restantes, IReadOnlyList<string> Errores)
    {
        /// <summary>Solo es completa si no queda nada anterior y todo se pudo comprobar.</summary>
        public bool Completa => Restantes == 0 && Errores.Count == 0;

        /// <summary>Sin fallos, pero con conexiones anteriores que aun no se devuelven (sin forzar).</summary>
        public bool EnDrenaje => Restantes > 0 && Errores.Count == 0;
    }

    /// <summary>
    /// Caso de uso <b>RotarCredenciales</b> (Process), unica operacion para la rotacion manual y la
    /// programada: avanza la generacion, espera el drenaje de las replicas, corta en la BD lo que
    /// quede, revoca su lease y comprueba que no quedan sesiones anteriores. Paridad con Java.
    /// <para><see cref="RotarSinForzar"/> solo avanza: las transacciones en curso terminan a su ritmo.
    /// <see cref="Estado"/> dice que falta y <see cref="ForzarCierre"/> corta lo pendiente.</para>
    /// </summary>
    public sealed class RotarCredenciales
    {
        /// <summary>Espera a que las replicas cierren sesiones de usuarios compartidos, tras ordenarlo.</summary>
        private static readonly TimeSpan GraciaEstaticas = TimeSpan.FromSeconds(5);

        private readonly IRegistroGeneracion _registro;
        private readonly IRepositorioDescriptor _descriptores;
        private readonly IRevocadorCredencial _revocador;
        private readonly ITerminadorSesiones _terminador;
        private readonly ProcesoAuditoria? _auditoria;
        private readonly TimeSpan? _limiteDrenaje;
        private readonly string _fuente;

        /// <param name="limiteDrenaje">Limite por defecto de <see cref="Rotar(string, string)"/> (y de
        /// la programada) antes de forzar el cierre; null = no forzar nunca.</param>
        public RotarCredenciales(IRegistroGeneracion registro, IRepositorioDescriptor descriptores,
            IRevocadorCredencial revocador, ITerminadorSesiones terminador,
            ProcesoAuditoria? auditoria, TimeSpan? limiteDrenaje)
            : this(registro, descriptores, revocador, terminador, auditoria, limiteDrenaje, Fuentes.Principal) { }

        private RotarCredenciales(IRegistroGeneracion registro, IRepositorioDescriptor descriptores,
            IRevocadorCredencial revocador, ITerminadorSesiones terminador,
            ProcesoAuditoria? auditoria, TimeSpan? limiteDrenaje, string fuente)
        {
            _fuente = Fuentes.Validar(fuente);
            _registro = registro;
            _descriptores = descriptores;
            _revocador = revocador;
            _terminador = terminador;
            _auditoria = auditoria;
            _limiteDrenaje = limiteDrenaje;
        }

        /// <summary>Las mismas operaciones, sobre otra fuente de la empresa. Rotar una no afecta a las demas.</summary>
        public RotarCredenciales EnFuente(string fuente) =>
            new(_registro, _descriptores, _revocador, _terminador, _auditoria, _limiteDrenaje, fuente);

        /// <summary>El rol con el que el registro y la auditoria conocen el pool.</summary>
        internal string Clave(string rol) => Fuentes.RolCalificado(_fuente, rol);

        /// <summary>Rotacion con la politica por defecto: con limite, o sin forzar si es null.</summary>
        public ResultadoRotacion Rotar(string empresa, string rol) =>
            _limiteDrenaje is TimeSpan limite ? Rotar(empresa, rol, limite) : RotarSinForzar(empresa, rol);

        /// <summary>Las transacciones en curso tienen hasta el limite para terminar; despues se cortan.</summary>
        public ResultadoRotacion Rotar(string empresa, string rol, TimeSpan limite) =>
            Ejecutar(empresa, rol, limite, "ROTAR_CREDENCIALES");

        /// <summary>
        /// Pasa a credenciales nuevas y vuelve de inmediato, sin cortar nada: cada conexion anterior se
        /// cierra cuando la aplicacion la devuelve. Si queda alguna, el acta esta <c>EnDrenaje</c>.
        /// </summary>
        public ResultadoRotacion RotarSinForzar(string empresa, string rol)
        {
            Descriptor d = BuscarDescriptor(empresa, rol);
            long generacion = _registro.Avanzar(empresa, Clave(rol));
            return Auditar(empresa, rol, "ROTAR_CREDENCIALES_SIN_FORZAR", Foto(d, empresa, rol, generacion));
        }

        /// <summary>Que queda de generaciones anteriores, sin cortar ni cambiar nada.</summary>
        public ResultadoRotacion Estado(string empresa, string rol) =>
            Foto(BuscarDescriptor(empresa, rol), empresa, rol, _registro.Actual(empresa, Clave(rol)));

        /// <summary>Corta ya lo que siga pendiente de rotaciones anteriores. No abre otra generacion.</summary>
        public ResultadoRotacion ForzarCierre(string empresa, string rol) =>
            Cerrar(BuscarDescriptor(empresa, rol), empresa, rol, _registro.Actual(empresa, Clave(rol)), TimeSpan.Zero,
                "FORZAR_CIERRE_CREDENCIALES");

        /// <summary>Clave comprometida: corta de inmediato, aunque haya transacciones en curso.</summary>
        public ResultadoRotacion RotarEmergencia(string empresa, string rol) =>
            Ejecutar(empresa, rol, TimeSpan.Zero, "ROTAR_CREDENCIALES_EMERGENCIA");

        private ResultadoRotacion Ejecutar(string empresa, string rol, TimeSpan espera, string accion)
        {
            Descriptor d = BuscarDescriptor(empresa, rol);
            return Cerrar(d, empresa, rol, _registro.Avanzar(empresa, Clave(rol)), espera, accion);
        }

        private Descriptor BuscarDescriptor(string empresa, string rol) =>
            _descriptores.Buscar(empresa, _fuente, rol) ?? throw new DescriptorNoEncontradoException(empresa, Clave(rol));

        private ResultadoRotacion Foto(Descriptor d, string empresa, string rol, long generacion)
        {
            IReadOnlyList<CredencialEnUso> previas = _registro.Anteriores(empresa, Clave(rol), generacion);
            var errores = new List<string>();
            int restantes = Restantes(d, empresa, rol, generacion, previas, errores);
            return new ResultadoRotacion(generacion, previas.Count, 0, 0, restantes, errores);
        }

        private ResultadoRotacion Auditar(string empresa, string rol, string accion, ResultadoRotacion r)
        {
            _auditoria?.Registrar(empresa, "*", accion,
                Clave(rol) + (r.Completa ? ":COMPLETA" : r.EnDrenaje ? ":EN_DRENAJE" : ":INCOMPLETA"));
            return r;
        }

        private ResultadoRotacion Cerrar(Descriptor d, string empresa, string rol, long generacion, TimeSpan espera,
            string accion)
        {
            IReadOnlyList<CredencialEnUso> previas = _registro.Anteriores(empresa, Clave(rol), generacion);

            IReadOnlyList<CredencialEnUso> quedan = previas;
            var reloj = Stopwatch.StartNew();
            while (quedan.Count > 0 && reloj.Elapsed < espera)
            {
                Thread.Sleep(100);
                quedan = _registro.Anteriores(empresa, Clave(rol), generacion);
            }

            var errores = new List<string>();
            int forzadas = quedan.Count(uso => !uso.Estatica && Cortar(d, uso, errores));
            if (quedan.Count > 0)
            {
                _registro.ExigirCierre(empresa, Clave(rol), generacion); // las replicas sueltan tambien su extremo
                forzadas += EsperarEstaticas(empresa, rol, generacion, quedan, errores);
            }
            int huerfanas = 0;
            try
            {
                huerfanas = _terminador.TerminarHuerfanas(d);
            }
            catch (Exception e)
            {
                errores.Add("sesiones huerfanas: " + e.Message);
            }
            int restantes = Restantes(d, empresa, rol, generacion, previas, errores);
            return Auditar(empresa, rol, accion,
                new ResultadoRotacion(generacion, previas.Count, forzadas, huerfanas, restantes, errores));
        }

        /// <summary>
        /// Un usuario estatico lo comparte la generacion nueva: no se corta en la BD, lo cierra la propia
        /// replica al recibir la orden. Devuelve cuantas cerro.
        /// </summary>
        private int EsperarEstaticas(string empresa, string rol, long generacion,
            IReadOnlyList<CredencialEnUso> quedan, List<string> errores)
        {
            int estaticas = quedan.Count(u => u.Estatica);
            int vivas = estaticas;
            var reloj = Stopwatch.StartNew();
            while (vivas > 0 && reloj.Elapsed < GraciaEstaticas)
            {
                Thread.Sleep(100);
                vivas = _registro.Anteriores(empresa, Clave(rol), generacion).Count(u => u.Estatica);
            }
            if (vivas > 0)
            {
                errores.Add($"{vivas} conexion(es) con credencial estatica sin cerrar: su replica no respondio");
            }
            return Math.Max(0, estaticas - vivas);
        }

        /// <summary>Corta la sesion y despues revoca: borrar antes el usuario la dejaria sin dueno.</summary>
        private bool Cortar(Descriptor d, CredencialEnUso uso, List<string> errores)
        {
            if (EnOtraBase(d, uso))
            {
                errores.Add($"usuario {uso.Usuario}: se abrio en {uso.Destino} y el pool ahora apunta a {d.Destino}; "
                    + "sigue anotado hasta que su replica lo cierre");
                return false;
            }
            try
            {
                int vivas = _terminador.Terminar(d, uso.Usuario);
                _revocador.Revocar(uso.LeaseId);
                if (vivas > 0)
                {
                    errores.Add($"usuario {uso.Usuario}: {vivas} sesion(es) sin cortar");
                    return false; // sigue en el registro: la proxima rotacion lo reintenta
                }
                _registro.Retirar(uso);
                return true;
            }
            catch (Exception e)
            {
                errores.Add($"usuario {uso.Usuario}: {e.Message}");
                return false;
            }
        }

        /// <summary>
        /// La base del pool cambio despues de abrir la conexion. Buscarla en la nueva daria cero y se perderia su rastro;
        /// a la anterior no se entra como administrador solo porque lo diga el registro.
        /// </summary>
        private static bool EnOtraBase(Descriptor d, CredencialEnUso uso) => uso.Destino.Length > 0 && uso.Destino != d.Destino;

        /// <summary>Anteriores vivas: las que ve la BD y las anotadas, sin contarlas dos veces.</summary>
        private int Restantes(Descriptor d, string empresa, string rol, long generacion,
            IReadOnlyList<CredencialEnUso> previas, List<string> errores)
        {
            IReadOnlyList<CredencialEnUso> anotadas = _registro.Anteriores(empresa, Clave(rol), generacion);
            int vivas = 0;
            foreach (CredencialEnUso uso in previas)
            {
                int anotada = anotadas.Contains(uso) ? 1 : 0;
                if (uso.Estatica || EnOtraBase(d, uso))
                {
                    vivas += anotada; // la generacion nueva usa el mismo usuario: contarlo no dice nada
                    continue;
                }
                try
                {
                    vivas += Math.Max(anotada, _terminador.Contar(d, uso.Usuario));
                }
                catch (Exception e)
                {
                    errores.Add($"comprobacion de {uso.Usuario}: {e.Message}");
                }
            }
            return vivas;
        }
    }

    /// <summary>
    /// Politica de rotacion <b>programada</b>: ejecuta <see cref="RotarCredenciales"/> cada periodo.
    /// Con varias replicas del plano de control rota una sola, la que toma el turno.
    /// </summary>
    public sealed class ProgramadorRotacion : IDisposable
    {
        private readonly RotarCredenciales _rotacion;
        private readonly IRegistroGeneracion _registro;
        private readonly Action<ResultadoRotacion?, Exception?> _alTerminar;
        private readonly List<Timer> _relojes = new();

        /// <param name="alTerminar">Recibe el acta, o la excepcion si no pudo ejecutarse (alertar).</param>
        public ProgramadorRotacion(RotarCredenciales rotacion, IRegistroGeneracion registro,
            Action<ResultadoRotacion?, Exception?> alTerminar)
        {
            _rotacion = rotacion;
            _registro = registro;
            _alTerminar = alTerminar;
        }

        public void Programar(string empresa, string rol, TimeSpan periodo) => Programar(_rotacion, empresa, rol, periodo);

        /// <summary>Como la anterior, para una fuente de la empresa.</summary>
        public void Programar(string empresa, string fuente, string rol, TimeSpan periodo) =>
            Programar(_rotacion.EnFuente(fuente), empresa, rol, periodo);

        private void Programar(RotarCredenciales rotacion, string empresa, string rol, TimeSpan periodo)
        {
            if (periodo < TimeSpan.FromMilliseconds(1))
            {
                throw new ArgumentException("el periodo de rotacion debe ser positivo", nameof(periodo));
            }
            TimeSpan turno = periodo * 0.8; // vence antes que el periodo: no se salta el siguiente ciclo
            object enCurso = new();
            lock (_relojes)
            {
                _relojes.Add(new Timer(_ =>
                {
                    if (!Monitor.TryEnter(enCurso))
                    {
                        return; // el ciclo anterior aun no termina
                    }
                    try { Ciclo(rotacion, empresa, rol, turno); }
                    finally { Monitor.Exit(enCurso); }
                }, null, periodo, periodo));
            }
        }

        private void Ciclo(RotarCredenciales rotacion, string empresa, string rol, TimeSpan turno)
        {
            ResultadoRotacion? acta = null;
            Exception? fallo = null;
            try
            {
                if (!_registro.TomarTurno(empresa, rotacion.Clave(rol), turno))
                {
                    return;
                }
                acta = rotacion.Rotar(empresa, rol);
            }
            catch (Exception e)
            {
                fallo = e; // un fallo no debe cancelar los ciclos siguientes
            }
            try { _alTerminar(acta, fallo); } catch { /* el aviso es del host; no detiene la programacion */ }
        }

        public void Dispose()
        {
            lock (_relojes)
            {
                _relojes.ForEach(t => t.Dispose());
                _relojes.Clear();
            }
        }
    }
}

namespace Jofrantoba.Go.ControlPlane.Adaptador
{
    /// <summary>Registro en memoria: una sola instancia o pruebas. Con replicas, usar Valkey.</summary>
    public sealed class RegistroGeneracionEnMemoria : IRegistroGeneracion, ISoloPruebas
    {
        private readonly object _gate = new();
        private readonly Dictionary<(string, string), long> _generaciones = new();
        private readonly Dictionary<string, CredencialEnUso> _usos = new();
        private readonly Dictionary<(string, string), long> _cierres = new();
        private readonly Dictionary<(string, string), DateTimeOffset> _turnos = new();

        public long Actual(string empresa, string rol)
        {
            lock (_gate) { return _generaciones.GetValueOrDefault((empresa, rol)); }
        }

        public long Avanzar(string empresa, string rol)
        {
            lock (_gate)
            {
                long nueva = Math.Max(Actual(empresa, rol) + 1, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
                return _generaciones[(empresa, rol)] = nueva;
            }
        }

        public bool Registrar(CredencialEnUso uso)
        {
            lock (_gate)
            {
                if (uso.Generacion < Actual(uso.Empresa, uso.Rol))
                {
                    return false;
                }
                _usos[uso.Id] = uso;
                return true;
            }
        }

        public void Retirar(CredencialEnUso uso)
        {
            lock (_gate) { _usos.Remove(uso.Id); }
        }

        public IReadOnlyList<CredencialEnUso> Anteriores(string empresa, string rol, long generacion)
        {
            lock (_gate)
            {
                return _usos.Values.Where(u => u.Empresa == empresa && u.Rol == rol && u.Generacion < generacion).ToList();
            }
        }

        public void ExigirCierre(string empresa, string rol, long generacion)
        {
            lock (_gate) { _cierres[(empresa, rol)] = Math.Max(CierreExigido(empresa, rol), generacion); }
        }

        public long CierreExigido(string empresa, string rol)
        {
            lock (_gate) { return _cierres.GetValueOrDefault((empresa, rol)); }
        }

        public bool TomarTurno(string empresa, string rol, TimeSpan vigencia)
        {
            lock (_gate)
            {
                DateTimeOffset ahora = DateTimeOffset.UtcNow;
                if (_turnos.TryGetValue((empresa, rol), out DateTimeOffset vence) && vence > ahora)
                {
                    return false;
                }
                _turnos[(empresa, rol)] = ahora + vigencia;
                return true;
            }
        }
    }
}
