using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Data.Common;
using System.Diagnostics;
using System.Threading;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Proceso;

namespace Jofrantoba.Go.Sdk
{
    /// <summary>
    /// Fachada embebible del Metodo GO (G1 - SDK embebido). Empaqueta el <b>flujo rector</b>
    /// en una sola API para la aplicacion: emitir concesion -> obtener conexion <b>sin
    /// credenciales</b> y con identidad del usuario final propagada (GO-08/GO-10) -> auditar.
    /// La app presenta solo (empresa, rol, usuarioFinal); nunca maneja usuario/clave de BD.
    ///
    /// <para><b>Con <see cref="Builder.Verificador"/></b> la app presenta el token del IdP y un rol: empresa y
    /// usuario salen del token ya verificado, y los metodos que los reciben como texto quedan deshabilitados.</para>
    ///
    /// <para>Los adaptadores Control-Out (registro, fuente de datos, auditoria, politica,
    /// revocacion) se inyectan por el <see cref="Builder"/>: el SDK no impone infraestructura.</para>
    ///
    /// <para><b>Con <see cref="Builder.Gobierno"/></b>, ademas, la aplicacion misma debe tener una concesion aprobada.
    /// Donde los metodos dicen <c>fuente</c> se indica entonces el <b>servicio</b>: el plano de control decide que base lo atiende.</para>
    ///
    /// <para>En produccion se construye con <see cref="Builder.ConstruirParaProduccion"/>, que falla si falta alguna de
    /// las protecciones y vigila las sesiones abiertas.</para>
    /// </summary>
    public sealed class ClienteGo : IDisposable
    {
        private readonly ProcesoConcesion _concesiones;
        private readonly IFuenteDatosMultiTenant _fuente;
        private readonly ProcesoAuditoria? _auditoria;
        private readonly AutorizarOperacion? _autorizador;
        private readonly RevocarAcceso? _revocador;
        private readonly IVerificadorIdentidad? _verificador;
        private readonly IPublicadorTelemetria? _telemetria;
        private readonly Autorizaciones? _autorizaciones; // null = no se comprueba que aplicacion es
        private readonly Timer? _vigia; // null = no se vigilan las sesiones abiertas
        private readonly TimeSpan? _vigilancia;
        private readonly ConcurrentDictionary<SesionGo, byte> _abiertas = new();

        private ClienteGo(
            ProcesoConcesion concesiones,
            IFuenteDatosMultiTenant fuente,
            ProcesoAuditoria? auditoria,
            AutorizarOperacion? autorizador,
            RevocarAcceso? revocador,
            IVerificadorIdentidad? verificador,
            IPublicadorTelemetria? telemetria,
            TimeSpan? vigilancia,
            IClienteGobierno? gobierno)
        {
            _autorizaciones = gobierno is null ? null : new Autorizaciones(gobierno);
            _concesiones = concesiones;
            _fuente = fuente;
            _auditoria = auditoria;
            _autorizador = autorizador;
            _revocador = revocador;
            _verificador = verificador;
            _telemetria = telemetria;
            _vigilancia = vigilancia;
            if (vigilancia is TimeSpan cada)
            {
                _vigia = new Timer(_ => CortarNoVigentes());
                _vigia.Change(cada, Timeout.InfiniteTimeSpan); // se rearma al terminar: no se solapa
            }
        }

        /// <summary>Las sesiones abiertas que vencieron, se revocaron o perdieron la autorizacion dejan de servir, aunque esten en uso.</summary>
        private void CortarNoVigentes()
        {
            _autorizaciones?.Renovar();
            foreach (SesionGo s in _abiertas.Keys)
            {
                try
                {
                    Concesion c = s.Concesion;
                    if (c.ExpiraEn <= DateTimeOffset.UtcNow)
                    {
                        s.Cortar("vencida");
                    }
                    else if (_concesiones.Revocado(c.Empresa, c.UsuarioFinal, c.EmitidaEn))
                    {
                        s.Cortar("revocada");
                    }
                    else if (!s.Autorizada)
                    {
                        s.Cortar("sin_autorizacion");
                    }
                }
                catch (Exception e) // sin lista de revocacion queda el vencimiento; se reintenta en el proximo ciclo
                {
                    Trace.TraceWarning("no se pudo comprobar o auditar una sesion abierta: " + e.Message);
                }
            }
            try { _vigia!.Change(_vigilancia!.Value, Timeout.InfiniteTimeSpan); } catch (ObjectDisposedException) { /* se cerro */ }
        }

        /// <summary>Deja de vigilar las sesiones. No cierra la fuente de datos, que es de quien la creo.</summary>
        public void Dispose() => _vigia?.Dispose();

        /// <summary>
        /// Abre una sesion para (empresa, rol, usuarioFinal): emite la concesion, obtiene una
        /// conexion del pool con la identidad ya propagada y audita la apertura. El secreto de BD
        /// nunca cruza la frontera hacia la app.
        /// </summary>
        public SesionGo AbrirSesion(string empresa, string rol, string usuarioFinal, TimeSpan ttl) =>
            AbrirSesion(empresa, Fuentes.Principal, rol, usuarioFinal, ttl);

        /// <summary>Como la anterior, en una fuente (base de datos) de la empresa; ver <see cref="Fuentes"/>.</summary>
        public SesionGo AbrirSesion(string empresa, string fuente, string rol, string usuarioFinal, TimeSpan ttl)
        {
            ExigirSinVerificador();
            return Abrir(empresa, fuente, rol, usuarioFinal, () => ttl);
        }

        /// <summary>
        /// Abre una sesion <b>sin usuario final</b>, para procesos por lotes. Requiere <see cref="Builder.Gobierno"/> y una
        /// concesion de tipo <c>machine</c>; en la base y en la auditoria figura el componente:
        /// <c>workload:tiendapay/conciliacion</c>.
        /// </summary>
        public SesionGo AbrirSesionMaquina(string empresa, string servicio, string perfil, TimeSpan ttl)
        {
            Autorizaciones g = _autorizaciones ?? throw new InvalidOperationException("gobierno no configurado en el ClienteGo");
            var ambito = new AmbitoAcceso(empresa, servicio, perfil, true);
            return Abrir(ambito, () => "workload:" + g.Exigir(ambito).Workload, () => ttl);
        }

        /// <summary>Como <see cref="EnTransaccion{T}"/>, sin usuario final; ver <see cref="AbrirSesionMaquina"/>.</summary>
        public T EnTransaccionMaquina<T>(string empresa, string servicio, string perfil, TimeSpan ttl,
            Func<SesionGo, DbTransaction, T> trabajo, PoliticaReintento? politica = null) =>
            Reintentar(() => AbrirSesionMaquina(empresa, servicio, perfil, ttl), trabajo, politica);

        /// <summary>
        /// Abre una sesion para quien indique el token del IdP, si tiene el <paramref name="rol"/>. No dura mas
        /// que el token, y uno emitido antes de una revocacion (GO-18) se rechaza.
        /// </summary>
        /// <exception cref="IdentidadRechazadaException">el token no es valido</exception>
        /// <exception cref="AccesoDenegadoException">no tiene el rol o fue revocado</exception>
        public SesionGo AbrirSesionConToken(string tokenIdp, string rol, TimeSpan ttl) =>
            AbrirSesionConToken(tokenIdp, Fuentes.Principal, rol, ttl);

        /// <summary>
        /// Como la anterior, en una fuente (base de datos) de la empresa. Fuera de la principal, el token debe
        /// traer el rol <b>de esa fuente</b>: <c>rrhh:lectura</c>. Tener <c>lectura</c> no basta.
        /// </summary>
        public SesionGo AbrirSesionConToken(string tokenIdp, string fuente, string rol, TimeSpan ttl) =>
            Abrir(Identificar(tokenIdp, fuente, rol), fuente, rol, ttl);

        private SesionGo Abrir(IdentidadVerificada quien, string fuente, string rol, TimeSpan ttl) =>
            Abrir(quien.Empresa, fuente, rol, quien.Usuario, () =>
            {
                if (_concesiones.Revocado(quien.Empresa, quien.Usuario, quien.EmitidaEn))
                {
                    throw Denegar(quien, Fuentes.RolCalificado(fuente, rol), "el acceso fue revocado");
                }
                TimeSpan resta = quien.ExpiraEn - DateTimeOffset.UtcNow;
                if (resta <= TimeSpan.Zero)
                {
                    throw new IdentidadRechazadaException("el token de identidad vencio");
                }
                return ttl < resta ? ttl : resta;
            });

        private IdentidadVerificada Identificar(string tokenIdp, string fuente, string rol)
        {
            if (_verificador is null)
            {
                throw new InvalidOperationException("verificador de identidad no configurado en el ClienteGo");
            }
            string exigido = Fuentes.RolCalificado(fuente, rol);
            long inicio = Stopwatch.GetTimestamp();
            string empresa = SinEmpresa;
            try
            {
                IdentidadVerificada quien = _verificador.Verificar(tokenIdp);
                empresa = quien.Empresa;
                return quien.Roles.Contains(exigido) ? quien : throw Denegar(quien, exigido, "el usuario no tiene el rol pedido");
            }
            catch (Exception e)
            {
                Anotar(empresa, exigido, Operacion.ResolverConcesion, e, inicio);
                throw;
            }
        }

        /// <summary>Lo que se publica como empresa cuando el token no permitio saberla.</summary>
        private const string SinEmpresa = "desconocida";

        private T Medir<T>(string empresa, string? rol, Operacion operacion, Func<T> trabajo)
        {
            long inicio = Stopwatch.GetTimestamp();
            try
            {
                T r = trabajo();
                _telemetria?.Anotar(empresa, rol, operacion, Resultado.Ok, null, inicio);
                return r;
            }
            catch (Exception e)
            {
                Anotar(empresa, rol, operacion, e, inicio);
                throw;
            }
        }

        private void Anotar(string empresa, string? rol, Operacion operacion, Exception e, long inicio)
        {
            bool sinCupo = e is ICupoAgotado;
            Resultado r = sinCupo || e is AccesoDenegadoException or IdentidadRechazadaException ? Resultado.Denegado : Resultado.FailClosed;
            _telemetria?.Anotar(empresa, rol, sinCupo ? Operacion.Cupo : operacion, r, null, inicio);
        }

        private AccesoDenegadoException Denegar(IdentidadVerificada quien, string rol, string motivo)
        {
            _auditoria?.Registrar(quien.Empresa, quien.Usuario, "SESION_DENEGADA", rol);
            return new AccesoDenegadoException(motivo);
        }

        private void ExigirSinVerificador()
        {
            if (_verificador != null)
            {
                throw new InvalidOperationException("con verificador de identidad la sesion se abre con el token del IdP");
            }
        }

        private SesionGo Abrir(string empresa, string fuente, string rol, string usuarioFinal, Func<TimeSpan> ttl) =>
            Abrir(new AmbitoAcceso(empresa, fuente, rol), () => usuarioFinal, ttl);

        private Autorizacion AutorizarAplicacion(AmbitoAcceso ambito, Func<string> usuario)
        {
            try
            {
                return _autorizaciones!.Exigir(ambito);
            }
            catch (AccesoDenegadoException)
            {
                _auditoria?.Registrar(ambito.Empresa, ambito.Maquina ? "workload" : usuario(), "APLICACION_DENEGADA",
                    Fuentes.RolCalificado(ambito.Servicio, ambito.Perfil));
                throw;
            }
        }

        private static TimeSpan Acotar(TimeSpan ttl, Autorizacion a)
        {
            TimeSpan resta = a.ConcesionExpira - DateTimeOffset.UtcNow;
            return resta <= TimeSpan.Zero ? throw new AccesoDenegadoException("la concesion de la aplicacion vencio")
                : ttl < resta ? ttl : resta;
        }

        /// <summary>Las operaciones salen de la politica que envia el plano de control, no de una copia de la aplicacion.</summary>
        private sealed class PoliticaRecibida : IRepositorioPolitica
        {
            private readonly Func<Autorizacion?> _actual;
            public PoliticaRecibida(Func<Autorizacion?> actual) { _actual = actual; }
            public ISet<string> OperacionesPermitidas(string empresa, string rol) =>
                _actual() is { } a ? new HashSet<string>(a.Operaciones) : new HashSet<string>();
        }

        private SesionGo Abrir(AmbitoAcceso ambito, Func<string> usuario, Func<TimeSpan> ttl)
        {
            string empresa = ambito.Empresa;
            string rol = ambito.Perfil;
            string calificado = Fuentes.RolCalificado(ambito.Servicio, rol);
            Autorizacion? a = _autorizaciones is null ? null
                : Medir(empresa, calificado, Operacion.ResolverConcesion, () => AutorizarAplicacion(ambito, usuario));
            string usuarioFinal = usuario();
            ResultadoEmision emision = Medir(empresa, calificado, Operacion.ResolverConcesion, () => _concesiones.Emitir(
                empresa, a?.Fuente ?? ambito.Servicio, rol, usuarioFinal, a is null ? ttl() : Acotar(ttl(), a)));
            Concesion c = emision.Concesion;
            DbConnection conexion = Medir(empresa, calificado, Operacion.AbrirPool,
                () => _fuente.GetConnection(c)); // GO-08 + identidad propagada
            try
            {
                _auditoria?.Registrar(empresa, usuarioFinal, "ABRIR_SESION", c.RolCalificado);
            }
            catch // sin rastro no hay sesion; la conexion no se pierde
            {
                try { conexion.Dispose(); } catch { /* importa el fallo original */ }
                throw;
            }
            Func<Autorizacion?>? actual = a is null ? null : () => _autorizaciones!.Vigente(ambito);
            AutorizarOperacion? autorizador = actual is null ? _autorizador : new AutorizarOperacion(new PoliticaRecibida(actual), _auditoria);
            var s = new SesionGo(emision.TokenOpaco, c, conexion, autorizador, _auditoria, x => _abiertas.TryRemove(x, out _), a, actual);
            if (_vigia != null)
            {
                _abiertas[s] = 0;
            }
            return s;
        }

        /// <summary>
        /// Ejecuta <paramref name="trabajo"/> dentro de una sesion y una <b>transaccion de BD</b>,
        /// con <b>reintento</b> ante errores transitorios (deadlock, serializacion, timeout, caida de
        /// conexion, recursos). Cada intento es una sesion+transaccion <b>fresca</b> (rollback limpio
        /// antes de reintentar: el pool no se envenena). Fail-closed: agotados los intentos o ante un
        /// error permanente, lanza. El <paramref name="trabajo"/> puede ejecutarse varias veces: lo que haga
        /// <b>fuera</b> de la BD debe ser idempotente.
        /// <para>Solo se reintenta lo que con seguridad <b>no se confirmo</b>. Si falla el commit y la BD no dijo que lo
        /// rechazo, lanza <see cref="ResultadoInciertoException"/>. Un fallo posterior al commit, como el de devolver la
        /// conexion, no oculta el resultado.</para>
        /// </summary>
        public T EnTransaccion<T>(string empresa, string rol, string usuarioFinal, TimeSpan ttl,
            Func<SesionGo, DbTransaction, T> trabajo, PoliticaReintento? politica = null) =>
            EnTransaccion(empresa, Fuentes.Principal, rol, usuarioFinal, ttl, trabajo, politica);

        /// <summary>Como la anterior, en una fuente. La transaccion abarca <b>solo esa base</b>.</summary>
        public T EnTransaccion<T>(string empresa, string fuente, string rol, string usuarioFinal, TimeSpan ttl,
            Func<SesionGo, DbTransaction, T> trabajo, PoliticaReintento? politica = null)
        {
            ExigirSinVerificador();
            return Reintentar(() => Abrir(empresa, fuente, rol, usuarioFinal, () => ttl), trabajo, politica);
        }

        /// <summary>Como <see cref="EnTransaccion{T}"/>, para quien indique el token del IdP.</summary>
        public T EnTransaccionConToken<T>(string tokenIdp, string rol, TimeSpan ttl,
            Func<SesionGo, DbTransaction, T> trabajo, PoliticaReintento? politica = null) =>
            EnTransaccionConToken(tokenIdp, Fuentes.Principal, rol, ttl, trabajo, politica);

        /// <summary>Como la anterior, en una fuente. La transaccion abarca <b>solo esa base</b>.</summary>
        public T EnTransaccionConToken<T>(string tokenIdp, string fuente, string rol, TimeSpan ttl,
            Func<SesionGo, DbTransaction, T> trabajo, PoliticaReintento? politica = null)
        {
            IdentidadVerificada quien = Identificar(tokenIdp, fuente, rol);
            return Reintentar(() => Abrir(quien, fuente, rol, ttl), trabajo, politica);
        }

        private static T Reintentar<T>(Func<SesionGo> sesion, Func<SesionGo, DbTransaction, T> trabajo,
            PoliticaReintento? politica)
        {
            politica ??= PoliticaReintento.PorDefecto;
            Exception? ultimo = null;
            for (int intento = 1; intento <= politica.MaxIntentos; intento++)
            {
                try
                {
                    return Intentar(sesion(), trabajo);
                }
                // Un resultado incierto quiza ya se aplico: repetirlo podria duplicarlo.
                catch (Exception e) when (e is not ResultadoInciertoException && politica.EsTransitorio(e))
                {
                    ultimo = e;
                    if (intento >= politica.MaxIntentos)
                    {
                        break; // agotado
                    }
                    Thread.Sleep(politica.Retardo(intento));
                }
                // Un error permanente (no transitorio) se propaga de inmediato: fail-closed.
            }
            throw new ReintentosAgotadosException(
                $"transaccion no completada tras {politica.MaxIntentos} intento(s)", politica.MaxIntentos, ultimo!);
        }

        private static T Intentar<T>(SesionGo s, Func<SesionGo, DbTransaction, T> trabajo)
        {
            bool confirmada = false;
            DbTransaction? tx = null;
            try
            {
                tx = s.Conexion.BeginTransaction();
                T r;
                try
                {
                    r = trabajo(s, tx);
                    Confirmar(tx);
                }
                catch
                {
                    try { tx.Rollback(); } catch { /* el pool la limpia o la descarta */ }
                    throw;
                }
                confirmada = true;
                return r;
            }
            finally
            {
                // Un fallo al cerrar no cambia lo que paso con la transaccion.
                try { tx?.Dispose(); } catch (Exception e) { AvisarCierre(e, confirmada); }
                try { s.Dispose(); } catch (Exception e) { AvisarCierre(e, confirmada); }
            }
        }

        private static void Confirmar(DbTransaction tx)
        {
            try
            {
                tx.Commit();
            }
            catch (Exception e) when (!PoliticaReintento.CommitRechazado(e))
            {
                throw new ResultadoInciertoException(e);
            }
        }

        private static void AvisarCierre(Exception e, bool confirmada) => Trace.TraceWarning(
            (confirmada ? "la transaccion se confirmo, pero fallo el cierre: " : "fallo el cierre tras una transaccion fallida: ") + e.Message);

        /// <summary>Variante sin valor de retorno de <see cref="EnTransaccion{T}"/>.</summary>
        public void EnTransaccion(string empresa, string rol, string usuarioFinal, TimeSpan ttl,
            Action<SesionGo, DbTransaction> trabajo, PoliticaReintento? politica = null) =>
            EnTransaccion(empresa, Fuentes.Principal, rol, usuarioFinal, ttl, trabajo, politica);

        /// <summary>Como la anterior, en una fuente. La transaccion abarca <b>solo esa base</b>.</summary>
        public void EnTransaccion(string empresa, string fuente, string rol, string usuarioFinal, TimeSpan ttl,
            Action<SesionGo, DbTransaction> trabajo, PoliticaReintento? politica = null) =>
            EnTransaccion<object?>(empresa, fuente, rol, usuarioFinal, ttl, (s, tx) => { trabajo(s, tx); return null; }, politica);

        /// <summary>Resuelve la concesion vigente para un token opaco (null si expiro o fue revocada).</summary>
        public Concesion? Resolver(string tokenOpaco)
        {
            long inicio = Stopwatch.GetTimestamp();
            try
            {
                Concesion? c = _concesiones.Resolver(tokenOpaco);
                _telemetria?.Anotar(c?.Empresa ?? SinEmpresa, c?.RolCalificado, Operacion.ResolverConcesion,
                    c is null ? Resultado.Denegado : Resultado.Ok, null, inicio);
                return c;
            }
            catch (Exception e)
            {
                Anotar(SinEmpresa, null, Operacion.ResolverConcesion, e, inicio);
                throw;
            }
        }

        /// <summary>Kill switch por usuario (T1): la siguiente resolucion ya ve el corte (GO-18).</summary>
        public void RevocarUsuario(string empresa, string usuarioFinal) =>
            Revocar(empresa, r => r.RevocarUsuario(empresa, usuarioFinal));

        /// <summary>Kill switch por empresa (T1): corta a todos sus usuarios.</summary>
        public void RevocarEmpresa(string empresa) => Revocar(empresa, r => r.RevocarEmpresa(empresa));

        private void Revocar(string empresa, Action<RevocarAcceso> corte)
        {
            RevocarAcceso r = Revocador();
            Medir<object?>(empresa, null, Operacion.Revocar, () => { corte(r); return null; });
        }

        private RevocarAcceso Revocador() =>
            _revocador ?? throw new InvalidOperationException("revocador no configurado en el ClienteGo");

        /// <summary>Punto de partida del cableado (composicion raiz) del SDK.</summary>
        public static Builder Crear() => new();

        /// <summary>Constructor fluido: concesiones y fuente son obligatorios; el resto, opcional.</summary>
        public sealed class Builder
        {
            private ProcesoConcesion? _concesiones;
            private IFuenteDatosMultiTenant? _fuente;
            private ProcesoAuditoria? _auditoria;
            private AutorizarOperacion? _autorizador;
            private RevocarAcceso? _revocador;
            private IVerificadorIdentidad? _verificador;
            private IPublicadorTelemetria? _telemetria;

            public Builder Concesiones(ProcesoConcesion concesiones) { _concesiones = concesiones; return this; }
            public Builder Fuente(IFuenteDatosMultiTenant fuente) { _fuente = fuente; return this; }
            public Builder Auditoria(ProcesoAuditoria auditoria) { _auditoria = auditoria; return this; }
            public Builder Autorizador(AutorizarOperacion autorizador) { _autorizador = autorizador; return this; }
            public Builder Revocador(RevocarAcceso revocador) { _revocador = revocador; return this; }

            /// <summary>Exige el token del IdP para abrir sesion.</summary>
            public Builder Verificador(IVerificadorIdentidad verificador) { _verificador = verificador; return this; }

            /// <summary>
            /// Publica cada apertura, resolucion, revocacion y rechazo, con su duracion (ADR-019). Nunca lleva
            /// secretos ni el usuario final; ese dato va en la auditoria.
            /// </summary>
            public Builder Telemetria(IPublicadorTelemetria telemetria) { _telemetria = telemetria; return this; }

            private TimeSpan? _vigilancia;
            private IClienteGobierno? _gobierno;

            /// <summary>
            /// Exige que <b>esta aplicacion</b> tenga una concesion aprobada para lo que abre, y toma de ahi la base y las
            /// operaciones permitidas. Reemplaza a <see cref="Autorizador"/>. La autorizacion se renueva con la vigilancia
            /// de sesiones (cada 5 s si no se indica otra cosa), que corta las que la pierden.
            /// </summary>
            public Builder Gobierno(IClienteGobierno gobierno) { _gobierno = gobierno; return this; }

            /// <summary>
            /// Revisa las sesiones abiertas cada <paramref name="cada"/> y corta las vencidas y las revocadas. Es lo que
            /// tarda, como mucho, en notarse una revocacion en una sesion que la aplicacion no cierra.
            /// </summary>
            public Builder VigilarSesiones(TimeSpan cada)
            {
                _vigilancia = cada >= TimeSpan.FromMilliseconds(1) ? cada
                    : throw new ArgumentException("la vigilancia debe ser de al menos 1 ms", nameof(cada));
                return this;
            }

            /// <summary>
            /// Exige todo lo que protege una instalacion real: identidad del IdP, gobierno de la aplicacion, revocacion, auditoria, y
            /// una fuente de datos con TLS, rotacion y cupo compartido con retencion. Vigila las sesiones abiertas (cada
            /// 5 s si no se indico otra cosa).
            /// </summary>
            /// <exception cref="InvalidOperationException">con <b>todo</b> lo que falta</exception>
            public ClienteGo ConstruirParaProduccion()
            {
                var faltan = new List<string>();
                if (_verificador is null) { faltan.Add("sin verificador, la aplicacion dice quien es el usuario"); }
                if (_gobierno is null) { faltan.Add("sin gobierno no se comprueba que aplicacion se conecta ni si tiene una concesion aprobada"); }
                if (_autorizador is null && _gobierno is null) { faltan.Add("sin autorizador no se controla que puede hacer cada rol"); }
                if (_revocador is null) { faltan.Add("sin revocador no se puede retirar un acceso"); }
                if (_auditoria is null) { faltan.Add("sin auditoria no queda rastro de los accesos"); }
                faltan.AddRange(_auditoria?.ProblemasProduccion() ?? Array.Empty<string>());
                faltan.AddRange(_concesiones?.ProblemasProduccion() ?? Array.Empty<string>());
                faltan.AddRange(_fuente?.ExigirProduccion() ?? Array.Empty<string>());
                if (faltan.Count > 0)
                {
                    throw new InvalidOperationException("no apto para produccion:\n- " + string.Join("\n- ", faltan));
                }
                _vigilancia ??= TimeSpan.FromSeconds(5);
                return Nuevo();
            }

            /// <summary>Para laboratorio y pruebas: no comprueba nada. En una instalacion real, <see cref="ConstruirParaProduccion"/>.</summary>
            public ClienteGo Construir()
            {
                Trace.TraceWarning("ClienteGo en modo laboratorio: no se comprueban las protecciones");
                return Nuevo();
            }

            private ClienteGo Nuevo()
            {
                if (_concesiones is null)
                {
                    throw new InvalidOperationException("ClienteGo requiere 'concesiones' (ProcesoConcesion)");
                }
                if (_fuente is null)
                {
                    throw new InvalidOperationException("ClienteGo requiere 'fuente' (IFuenteDatosMultiTenant)");
                }
                if (_gobierno != null)
                {
                    if (_autorizador != null)
                    {
                        throw new InvalidOperationException("con 'gobierno' la politica la da el plano de control: quita 'autorizador'");
                    }
                    _vigilancia ??= TimeSpan.FromSeconds(5);
                }
                return new ClienteGo(_concesiones, _fuente, _auditoria, _autorizador, _revocador, _verificador, _telemetria,
                    _vigilancia, _gobierno);
            }
        }
    }
}
