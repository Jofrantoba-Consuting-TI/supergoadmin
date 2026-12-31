using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Data;
using System.Data.Common;
using System.Linq;
using System.Net.Sockets;
using System.Runtime.ExceptionServices;
using System.Threading;
using System.Threading.Tasks;
using Jofrantoba.Go.Adapters.Cupo;
using Jofrantoba.Go.Adapters.Rotacion;
using Jofrantoba.Go.Adapters.Transporte;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;

namespace Jofrantoba.Go.Adapters.Jdbc
{
    /// <summary>
    /// Abre una conexion fisica real para un descriptor con una credencial ya resuelta por GO.
    /// Inyectado por el borde (el modulo no depende de ningun driver ADO.NET concreto): construye
    /// la cadena de conexion nativa por motor y devuelve la conexion <b>abierta</b>. GO-08: el
    /// usuario/secreto provienen del proveedor dinamico, nunca del llamador.
    /// </summary>
    public delegate DbConnection AbridorConexionFisica(Descriptor descriptor, string usuario, string secreto);

    /// <summary>
    /// Adaptador Control-Out de <see cref="IFuenteDatosMultiTenant"/> con <b>pool por (empresa, fuente, rol)</b>,
    /// equivalente .NET del pool HikariCP de Java (ADR-018). Cada conexion fisica nueva toma una
    /// <b>credencial dinamica fresca</b> de OpenBao, de modo que una rotacion de raiz no corta las
    /// conexiones vivas (T2 - INC-02, SPK-02 P5). La identidad del usuario final se propaga en cada
    /// prestamo (sobrescribe el GUC previo; fail-closed). <c>minIdle=0</c>: no precalienta.
    /// <para><b>Vigencia</b>: cada conexion se retira al 70-80 % del TTL de su credencial.
    /// <b>Rotacion</b> (con <see cref="OpcionesRotacion"/>): al cambiar la generacion se crea un pool
    /// nuevo, los prestamos pasan a el y el anterior se drena y se cierra.</para>
    /// <para><b>El abridor debe usar <c>Pooling=false</c></b>: si no, cerrar la fisica la devuelve al
    /// pool interno del driver y su sesion sigue abierta en la BD. Con rotacion, cupo o
    /// definicion central se exige. <see cref="BordeBd.Abridor(Func{string, string, DbConnection}, Func{Descriptor, TransporteBd})"/>
    /// lo cumple y ademas presenta la conexion con su <see cref="Fuentes.MarcaSesion"/>; un abridor propio debe ponerla
    /// (<c>Application Name</c>), o la rotacion no reconocera sus sesiones si el usuario se borra antes.</para>
    /// <para><b>Cupo</b> (con <see cref="OpcionesCupo"/>): limita las conexiones <b>abiertas</b> de cada base
    /// sumando todas las replicas y servicios. Si otro pool espera un lugar, este cierra sus ociosas y,
    /// si tiene mas que el otro, tambien alguna al devolverse.</para>
    /// <para><b>Definicion central</b> (si el repositorio es <see cref="IRepositorioDefinicionPool"/>): el tamaño
    /// sale de la definicion, que se relee cada 5 s. Un tamaño nuevo se aplica en caliente; si cambia el destino
    /// se pasa a otro pool; si se desactiva, no se presta mas. Lo que esta en curso termina con calma.</para>
    /// </summary>
    public sealed class FuenteDatosMultiTenantPool : IFuenteDatosMultiTenant, IDisposable
    {
        private const string SEP = "\u001f";

        private readonly IRepositorioDescriptor _descriptores;
        private readonly IRepositorioDefinicionPool? _definiciones; // null = los pools no se definen de forma central
        private readonly IProveedorCredencial _proveedor;
        private readonly IPropagadorIdentidad _propagador;
        private readonly AbridorConexionFisica _abridor;
        private readonly int _tamanoPool;
        private readonly OpcionesRotacion? _rotacion; // null = sin rotacion por generaciones
        private readonly OpcionesCupo? _cupo;         // null = sin cupo por empresa
        private volatile bool _soloCifrado;           // modo produccion
        private readonly ConcurrentDictionary<PoolPorClave, byte> _conCupo = new(); // incluye los que se drenan
        private readonly Timer? _pulso;
        private int _pulsando;
        private readonly ConcurrentDictionary<string, PoolPorClave> _pools = new();
        private readonly ConcurrentDictionary<string, object> _cambios = new();
        private readonly ConcurrentDictionary<Task, byte> _pendientes = new(); // drenajes y revocaciones
        private readonly ConcurrentDictionary<string, byte> _reemplazando = new();
        private readonly CancellationTokenSource _cierre = new();
        private readonly Timer _vigia;
        private int _vigilando;
        private readonly Timer? _relector;
        private int _releyendo;
        private static readonly TimeSpan ReleerDefiniciones = TimeSpan.FromSeconds(5);

        /// <summary>Vida maxima de una conexion aunque su credencial dure mas o no informe TTL (como Java).</summary>
        private static readonly TimeSpan VidaMaxima = TimeSpan.FromMinutes(30);

        /// <summary>Espera total por una conexion con el pool lleno; al vencer, falla (como Java).</summary>
        internal TimeSpan EsperaMaxima { get; set; } = TimeSpan.FromSeconds(30);

        public FuenteDatosMultiTenantPool(
            IRepositorioDescriptor descriptores,
            IProveedorCredencial proveedor,
            IPropagadorIdentidad propagador,
            int tamanoPool,
            AbridorConexionFisica abridor,
            OpcionesRotacion? rotacion = null,
            OpcionesCupo? cupo = null)
        {
            _cupo = cupo;
            _descriptores = descriptores;
            _definiciones = descriptores as IRepositorioDefinicionPool;
            _proveedor = proveedor;
            _propagador = propagador;
            _tamanoPool = tamanoPool;
            _abridor = abridor;
            _rotacion = rotacion;
            TimeSpan intervalo = rotacion?.Intervalo ?? TimeSpan.FromSeconds(1);
            _vigia = new Timer(_ => Vigilar(), null, intervalo, intervalo);
            if (_definiciones != null)
            {
                _relector = new Timer(_ => AplicarDefiniciones(), null, ReleerDefiniciones, ReleerDefiniciones);
            }
            if (cupo != null)
            {
                _pulso = new Timer(_ => PulsoCupo(), null, ParticipanteCupo.CadaPulso, ParticipanteCupo.CadaPulso);
            }
        }

        public IReadOnlyList<string> ExigirProduccion()
        {
            _soloCifrado = true;
            var faltan = new List<string>(_proveedor.ProblemasProduccion());
            if (_abridor.Target is not BordeBd.AbridorConTransporte)
            {
                faltan.Add("el abridor no declara su transporte (falta BordeBd.Abridor)");
            }
            if (_rotacion == null)
            {
                faltan.Add("sin rotacion no hay registro de las credenciales en uso ni se revocan al cerrar");
            }
            else if (_rotacion.Registro is ISoloPruebas)
            {
                faltan.Add("el registro de credenciales en uso solo lo ve una replica");
            }
            if (_cupo == null)
            {
                faltan.Add("sin cupo nada limita las conexiones abiertas entre replicas");
            }
            else
            {
                faltan.AddRange(new[] { _cupo.Control, _cupo.Servidor }.OfType<IControlCupos>().Distinct()
                    .SelectMany(c => c.ProblemasProduccion()).Distinct());
            }
            return faltan;
        }

        public DbConnection GetConnection(Concesion concesion)
        {
            string clave = Clave(concesion.Empresa, concesion.Fuente, concesion.Rol);
            var reloj = System.Diagnostics.Stopwatch.StartNew();
            while (true)
            {
                PoolPorClave pool = _pools.GetOrAdd(clave, _ => CrearPool(concesion.Empresa, concesion.Fuente, concesion.Rol));
                Fisica fisica;
                try
                {
                    fisica = pool.Prestar(EsperaMaxima - reloj.Elapsed);
                }
                catch (GeneracionRetiradaException) when (!_cierre.IsCancellationRequested)
                {
                    if (_rotacion != null)
                    {
                        Reemplazar(clave, Atrasado); // el pool quedo atras: pasar al vigente y reintentar
                    }
                    continue;
                }
                try
                {
                    // Identidad del usuario final en cada prestamo (sobrescribe cualquier GUC previo).
                    // El SET del propagador actua ademas como SONDA DE VIDA: si la fisica esta muerta
                    // (p.ej. la red se corto), falla aqui.
                    pool.Propagador.Aplicar(fisica.Conexion, concesion);
                }
                catch (Exception e)
                {
                    // Auto-sanacion: una fisica que no acepta el SET se DESCARTA (no se re-encola), para
                    // que un siguiente prestamo cree una fresca. Asi el pool se recupera tras un corte de
                    // red sin quedar atascado reusando conexiones muertas. El reintento del SDK consigue
                    // una conexion sana. Fail-closed: aqui se propaga el fallo.
                    pool.Cerrar(fisica);
                    throw new PoolDatosException("fallo al propagar identidad en el prestamo", e);
                }
                return new ConexionAgrupada(fisica, pool);
            }
        }

        /// <summary>Mantiene vigentes los permisos y cede ociosas si otro pool espera. No se solapa.</summary>
        private void PulsoCupo()
        {
            if (Interlocked.Exchange(ref _pulsando, 1) == 1)
            {
                return;
            }
            try
            {
                foreach (PoolPorClave pool in _conCupo.Keys)
                {
                    pool.PulsoCupo();
                }
            }
            catch (Exception e)
            {
                System.Diagnostics.Trace.TraceWarning("fallo el pulso del cupo: " + e.Message);
            }
            finally
            {
                Volatile.Write(ref _pulsando, 0);
            }
        }

        /// <summary>Retira ociosas por vencer y pasa a la generacion vigente. No se solapa.</summary>
        private void Vigilar()
        {
            if (Interlocked.Exchange(ref _vigilando, 1) == 1)
            {
                return;
            }
            try
            {
                foreach (KeyValuePair<string, PoolPorClave> p in _pools)
                {
                    try
                    {
                        p.Value.RetirarPorVencer();
                        if (_rotacion != null)
                        {
                            ReemplazarAparte(p.Key, p.Value, Atrasado);
                        }
                    }
                    catch (Exception e)
                    {
                        // Sigue el pool anterior; se reintenta en el proximo ciclo.
                        System.Diagnostics.Trace.TraceWarning("no se pudo pasar a la generacion vigente: " + e.Message);
                    }
                }
            }
            finally
            {
                Volatile.Write(ref _vigilando, 0);
            }
        }

        private bool Atrasado(PoolPorClave p) =>
            _rotacion!.Registro.Actual(p.Empresa, p.RolCalificado) > p.Generacion;

        /// <summary>Sin hacer esperar a los demas pools: si una base no responde, solo se retrasa el suyo.</summary>
        private void ReemplazarAparte(string clave, PoolPorClave pool, Func<PoolPorClave, bool> atrasado)
        {
            if (!atrasado(pool) || !_reemplazando.TryAdd(clave, 0))
            {
                return;
            }
            EnSegundoPlano(() =>
            {
                try
                {
                    Reemplazar(clave, atrasado);
                }
                catch (Exception e)
                {
                    // Sigue el pool anterior; se reintenta en el proximo ciclo.
                    System.Diagnostics.Trace.TraceWarning("no se pudo pasar a un pool nuevo: " + e.Message);
                }
                finally
                {
                    _reemplazando.TryRemove(clave, out _);
                }
            });
        }

        /// <summary>Aplica lo que haya cambiado en el plano de control. No se solapa.</summary>
        private void AplicarDefiniciones()
        {
            if (Interlocked.Exchange(ref _releyendo, 1) == 1)
            {
                return;
            }
            try
            {
                foreach (KeyValuePair<string, PoolPorClave> p in _pools)
                {
                    try
                    {
                        AplicarDefinicion(p.Key, p.Value);
                    }
                    catch (Exception e)
                    {
                        // El pool sigue igual; se reintenta en el proximo ciclo.
                        System.Diagnostics.Trace.TraceWarning("no se pudo actualizar un pool: " + e.Message);
                    }
                }
            }
            finally
            {
                Volatile.Write(ref _releyendo, 0);
            }
        }

        private void AplicarDefinicion(string clave, PoolPorClave pool)
        {
            DefinicionPool? def = _definiciones!.Definicion(pool.Empresa, pool.Fuente, pool.Rol);
            if (def == null)
            {
                if (_pools.TryRemove(new KeyValuePair<string, PoolPorClave>(clave, pool)))
                {
                    Retirar(pool);
                }
            }
            else if (def.Descriptor != pool.Descriptor)
            {
                ReemplazarAparte(clave, pool, p => def.Descriptor != p.Descriptor);
            }
            else if (def.Tamano != pool.Max)
            {
                pool.Redimensionar(def.Tamano);
            }
        }

        private void Retirar(PoolPorClave pool) => EnSegundoPlano(() =>
        {
            pool.Drenar(_rotacion?.LimiteDrenaje, _rotacion?.Intervalo ?? ReleerDefiniciones,
                () => CierreExigido(pool), _cierre.Token);
            _conCupo.TryRemove(pool, out _);
        });

        /// <summary>
        /// Si el pool esta atrasado, crea y prueba uno nuevo, lo publica y drena el anterior en segundo plano.
        /// Si el nuevo no abre, el anterior sigue en servicio.
        /// </summary>
        private void Reemplazar(string clave, Func<PoolPorClave, bool> atrasado)
        {
            lock (_cambios.GetOrAdd(clave, _ => new object()))
            {
                if (_cierre.IsCancellationRequested || !_pools.TryGetValue(clave, out PoolPorClave? anterior)
                    || !atrasado(anterior))
                {
                    return;
                }
                PoolPorClave nuevo = CrearPool(anterior.Empresa, anterior.Fuente, anterior.Rol);
                if (_definiciones == null)
                {
                    nuevo.Redimensionar(anterior.Max); // conserva el tamaño ajustado en caliente
                }
                try
                {
                    nuevo.Devolver(nuevo.Prestar(EsperaMaxima)); // prueba: abre una conexion con credencial nueva
                }
                catch
                {
                    _conCupo.TryRemove(nuevo, out _);
                    throw;
                }
                _pools[clave] = nuevo;
                if (_cierre.IsCancellationRequested)
                {
                    nuevo.Dispose(); // la fuente se cerro mientras se creaba
                }
                Retirar(anterior);
            }
        }

        private bool CierreExigido(PoolPorClave pool)
        {
            try
            {
                return _rotacion != null
                    && _rotacion.Registro.CierreExigido(pool.Empresa, pool.RolCalificado) > pool.Generacion;
            }
            catch (Exception)
            {
                return false; // registro caido: no se corta nada por no poder preguntar
            }
        }

        private void EnSegundoPlano(Action accion)
        {
            Task t = new(accion, TaskCreationOptions.LongRunning);
            _pendientes[t] = 0;
            t.ContinueWith(x => { _ = x.Exception; _pendientes.TryRemove(x, out _); }, TaskScheduler.Default);
            t.Start(TaskScheduler.Default);
        }

        /// <summary>
        /// Cambia <b>en caliente</b> el tamaño maximo del pool de (empresa, rol), arriba o abajo,
        /// sin recrear el pool ni cortar conexiones vivas (ADR-018). No-op si ese pool aun no existe. Con
        /// definicion central manda la definicion: lo que se fije aqui dura hasta su proxima lectura.
        /// </summary>
        public void Redimensionar(string empresa, string rol, int nuevoMaximo) =>
            Redimensionar(empresa, Fuentes.Principal, rol, nuevoMaximo);

        /// <summary>Como la anterior, para una fuente de la empresa.</summary>
        public void Redimensionar(string empresa, string fuente, string rol, int nuevoMaximo)
        {
            if (nuevoMaximo < 1)
            {
                throw new ArgumentException($"el tamaño del pool debe ser >= 1 (fue {nuevoMaximo})", nameof(nuevoMaximo));
            }
            if (_pools.TryGetValue(Clave(empresa, fuente, rol), out PoolPorClave? pool))
            {
                pool.Redimensionar(nuevoMaximo);
            }
        }

        /// <summary>
        /// Recicla las conexiones del pool de (empresa, rol): cierra ya las ociosas y las prestadas al
        /// devolverse. No corta trabajo en curso. No-op si ese pool aun no existe.
        /// </summary>
        public void Reciclar(string empresa, string rol) => Reciclar(empresa, Fuentes.Principal, rol);

        /// <summary>Como la anterior, para una fuente de la empresa.</summary>
        public void Reciclar(string empresa, string fuente, string rol)
        {
            if (_pools.TryGetValue(Clave(empresa, fuente, rol), out PoolPorClave? pool))
            {
                pool.Reciclar();
            }
        }

        /// <summary>Tamaño maximo actual del pool de (empresa, rol); 0 si no existe (observabilidad/ops).</summary>
        public int MaximoActual(string empresa, string rol) => MaximoActual(empresa, Fuentes.Principal, rol);

        /// <summary>Como la anterior, para una fuente de la empresa.</summary>
        public int MaximoActual(string empresa, string fuente, string rol) =>
            _pools.TryGetValue(Clave(empresa, fuente, rol), out PoolPorClave? pool) ? pool.Max : 0;

        private PoolPorClave CrearPool(string empresa, string fuente, string rol)
        {
            DefinicionPool? def = _definiciones?.Definicion(empresa, fuente, rol);
            Descriptor d = (_definiciones == null ? _descriptores.Buscar(empresa, fuente, rol) : def?.Descriptor)
                ?? throw new KeyNotFoundException($"sin descriptor para (empresa={empresa}, fuente={fuente}, rol={rol})");
            if (d.Fuente != fuente) // con otra, la rotacion buscaria sus conexiones donde no estan
            {
                throw new InvalidOperationException($"el descriptor {d.IdDescriptor} no es de la fuente {fuente}");
            }
            if (_soloCifrado && (_abridor.Target as BordeBd.AbridorConTransporte)?.Transporte(d).Modo != ModoTransporte.Tls)
            {
                throw new InvalidOperationException($"en produccion no se abre {empresa}/{fuente} sin TLS");
            }
            IPropagadorIdentidad delMotor = _propagador.ParaMotor(d.Motor);
            string calificado = Fuentes.RolCalificado(fuente, rol);

            long generacion = _rotacion?.Registro.Actual(empresa, calificado) ?? 0;

            ParticipanteCupo? participante = _cupo == null ? null : new ParticipanteCupo(_cupo, d);

            PoolPorClave? pool = null;

            Fisica Fabrica(string? permiso)
            {
                if (permiso != null)
                {
                    _conCupo[pool!] = 0; // al abrir la primera: un pool que no abre no necesita pulso
                }
                CredencialEfimera cred = _proveedor.Obtener(d);
                try
                {
                    DateTimeOffset retirarEn = RetirarEn(DateTimeOffset.UtcNow, cred.ExpiraEn);
                    if (permiso != null)
                    {
                        participante!.Abriendo(permiso, cred.Usuario);
                    }
                    if (_rotacion == null)
                    {
                        DbConnection sola = Abrir(d, cred, permiso != null);
                        if (permiso != null || _definiciones != null)
                        {
                            ExigirSinPoolDelDriver(sola);
                        }
                        return new Fisica(sola, retirarEn, null, permiso);
                    }
                    var uso = new CredencialEnUso(Guid.NewGuid().ToString(), empresa, calificado, generacion,
                        cred.Usuario, cred.LeaseId, _rotacion.Replica, d.Destino);
                    Registrar(uso);
                    try
                    {
                        DbConnection cx = Abrir(d, cred, permiso != null);
                        ExigirSinPoolDelDriver(cx);
                        return new Fisica(cx, retirarEn, uso, permiso);
                    }
                    catch
                    {
                        Liberar(uso);
                        throw;
                    }
                }
                finally
                {
                    cred.Limpiar(); // el secreto efimero no permanece en memoria
                }
            }

            pool = new PoolPorClave(d, delMotor, empresa, fuente, rol, generacion, Fabrica, def?.Tamano ?? _tamanoPool,
                uso => EnSegundoPlano(() => Liberar(uso)), participante);
            return pool;
        }

        private DbConnection Abrir(Descriptor d, CredencialEfimera cred, bool conCupo)
        {
            try
            {
                return _abridor(d, cred.Usuario, new string(cred.Secreto));
            }
            catch (Exception e) when (conCupo && !NoAbrio(e))
            {
                throw new AperturaInciertaException(e);
            }
        }

        /// <summary>La apertura fallo, pero la sesion puede existir en la BD.</summary>
        private sealed class AperturaInciertaException : Exception
        {
            public AperturaInciertaException(Exception causa) : base(causa.Message, causa) { }
        }

        /// <summary>Consta que no quedo una sesion en la BD? Solo si no se llego al servidor o si este rechazo la entrada.</summary>
        internal static bool NoAbrio(Exception e)
        {
            for (Exception? t = e; t != null; t = t.InnerException)
            {
                if (t is SocketException { SocketErrorCode: SocketError.ConnectionRefused or SocketError.HostNotFound
                    or SocketError.HostUnreachable or SocketError.NetworkUnreachable })
                {
                    return true;
                }
                if (t is DbException b)
                {
                    string estado = b.SqlState ?? "";
                    int numero = t.GetType().GetProperty("Number")?.GetValue(t) is { } n ? Convert.ToInt32(n) : 0;
                    if (estado.StartsWith("28", StringComparison.Ordinal) || estado is "3D000" or "53300" or "57P03" or "08004"
                        || t.GetType().Name switch
                        {
                            "MySqlException" => numero is 1040 or 1045 or 1049 or 1203 or 1226,
                            "SqlException" => numero is 4060 or 18456,
                            "OracleException" => numero is 18 or 1017 or 12505 or 12514 or 12516 or 12519 or 12520 or 12541 or 28000,
                            _ => false,
                        })
                    {
                        return true;
                    }
                }
            }
            return false;
        }

        /// <summary>Anota la credencial antes de abrir; si no se puede, la revoca (fail-closed).</summary>
        private void Registrar(CredencialEnUso uso)
        {
            bool vigente = false;
            try
            {
                vigente = _rotacion!.Registro.Registrar(uso);
            }
            finally
            {
                if (!vigente)
                {
                    RevocarSinFallar(uso);
                }
            }
            if (!vigente)
            {
                throw new GeneracionRetiradaException();
            }
        }

        /// <summary>
        /// Si la revocacion falla, la credencial sigue anotada: la proxima rotacion la encuentra y la
        /// corta, en lugar de perderle el rastro.
        /// </summary>
        private void Liberar(CredencialEnUso uso)
        {
            if (RevocarSinFallar(uso))
            {
                _rotacion!.Registro.Retirar(uso);
            }
        }

        private bool RevocarSinFallar(CredencialEnUso uso)
        {
            try
            {
                _rotacion!.Revocador.Revocar(uso.LeaseId);
                return true;
            }
            catch (Exception e)
            {
                System.Diagnostics.Trace.TraceWarning("no se pudo revocar una credencial de BD: " + e.Message);
                return false;
            }
        }

        private static void ExigirSinPoolDelDriver(DbConnection cx)
        {
            var cs = new DbConnectionStringBuilder { ConnectionString = cx.ConnectionString ?? "" };
            if (!cs.TryGetValue("Pooling", out object? v)
                || !(v?.ToString()?.Trim().ToLowerInvariant() is "false" or "no" or "0"))
            {
                cx.Dispose();
                throw new AperturaInciertaException(new InvalidOperationException(
                    "la rotacion, el cupo y la definicion central exigen Pooling=false en el abridor: con el pool del driver, cerrar no termina la sesion"));
            }
        }

        /// <summary>70-80 % del TTL, al azar para que no se renueven todas a la vez; nunca mas de 30 min.</summary>
        internal static DateTimeOffset RetirarEn(DateTimeOffset ahora, DateTimeOffset expiraEn)
        {
            TimeSpan ttl = expiraEn - ahora;
            TimeSpan vida = ttl <= TimeSpan.Zero ? VidaMaxima : ttl * (0.70 + 0.10 * Random.Shared.NextDouble());
            return ahora + (vida < VidaMaxima ? vida : VidaMaxima);
        }

        private static string Clave(string empresa, string fuente, string rol) =>
            string.Join(SEP, empresa, Fuentes.Validar(fuente), rol);

        public void Dispose()
        {
            _cierre.Cancel(); // los drenajes dejan de esperar y cierran lo suyo
            _vigia.Dispose();
            _relector?.Dispose();
            foreach (PoolPorClave pool in _pools.Values)
            {
                pool.Dispose();
            }
            _pools.Clear();
            _pulso?.Dispose();
            try { Task.WaitAll(_pendientes.Keys.ToArray(), TimeSpan.FromSeconds(10)); } catch (AggregateException) { }
        }

        /// <summary>Lo que se espera a una BD que no responde al devolver o cerrar una conexion.</summary>
        private static readonly TimeSpan LimiteEspera = TimeSpan.FromSeconds(5);

        /// <summary>La generacion del pool ya fue reemplazada: usar el pool vigente.</summary>
        internal sealed class GeneracionRetiradaException : Exception
        {
            public GeneracionRetiradaException() : base("la generacion de credenciales ya fue rotada") { }
        }

        /// <summary>Conexion fisica con el momento de su retiro y el rastro de su credencial.</summary>
        internal sealed class Fisica
        {
            private int _cerrada;
            private volatile bool _reciclada;

            public Fisica(DbConnection conexion, DateTimeOffset retirarEn, CredencialEnUso? uso, string? permiso)
            {
                Permiso = permiso;
                Conexion = conexion;
                RetirarEn = retirarEn;
                Uso = uso;
            }

            public DbConnection Conexion { get; }
            public DateTimeOffset RetirarEn { get; }
            public CredencialEnUso? Uso { get; }
            public string? Permiso { get; } // lugar que ocupa en el cupo
            public bool VistaOciosa { get; set; } // ya estaba ociosa en el pulso anterior
            public bool PorVencer => _reciclada || DateTimeOffset.UtcNow >= RetirarEn;
            public void Reciclar() => _reciclada = true;
            public bool TomarCierre() => Interlocked.Exchange(ref _cerrada, 1) == 0;
        }

        public sealed class PoolDatosException : Exception
        {
            public PoolDatosException(string msg, Exception causa) : base(msg, causa) { }
        }

        /// <summary>Sub-pool acotado de una generacion para una clave (empresa, fuente, rol). minIdle=0.</summary>
        internal sealed class PoolPorClave : IDisposable
        {
            private readonly Func<string?, Fisica> _fabrica;
            private readonly ParticipanteCupo? _cupo;
            private bool _cupoLleno;    // el ultimo intento no encontro lugar
            private long _proximoIntento; // con el cupo lleno, no preguntar mas seguido
            private readonly Action<CredencialEnUso> _alCerrar;
            private readonly object _gate = new();
            private readonly Stack<Fisica> _idle = new();
            private readonly HashSet<Fisica> _prestadas = new();
            private int _max;
            private int _total;     // conexiones fisicas (ociosas + prestadas + abriendose)
            private bool _retirado; // ya hay otra generacion: no presta y cierra lo que se devuelve
            private bool _cerrado;

            public PoolPorClave(Descriptor descriptor, IPropagadorIdentidad propagador, string empresa, string fuente,
                string rol, long generacion, Func<string?, Fisica> fabrica, int max,
                Action<CredencialEnUso> alCerrar, ParticipanteCupo? cupo)
            {
                _cupo = cupo;
                Descriptor = descriptor;
                Propagador = propagador;
                Empresa = empresa;
                Fuente = fuente;
                Rol = rol;
                Generacion = generacion;
                _fabrica = fabrica;
                _max = max;
                _alCerrar = alCerrar;
            }

            public Descriptor Descriptor { get; }
            public IPropagadorIdentidad Propagador { get; }
            public string Empresa { get; }
            public string Fuente { get; }
            public string Rol { get; }
            /// <summary>Con el que lo conoce el registro de generaciones.</summary>
            public string RolCalificado => Fuentes.RolCalificado(Fuente, Rol);
            public long Generacion { get; }

            public int Max
            {
                get { lock (_gate) { return _max; } }
            }

            public void Redimensionar(int nuevo)
            {
                lock (_gate)
                {
                    _max = nuevo;
                    Monitor.PulseAll(_gate);
                }
            }

            public Fisica Prestar(TimeSpan espera)
            {
                var reloj = System.Diagnostics.Stopwatch.StartNew();
                while (true)
                {
                    Fisica? ociosa = null;
                    lock (_gate)
                    {
                        ExigirVigente();
                        if (_idle.Count > 0)
                        {
                            ociosa = _idle.Pop();
                            ociosa.VistaOciosa = false;
                            _prestadas.Add(ociosa);
                        }
                        else if (_total < _max && _cupoLleno && Environment.TickCount64 < _proximoIntento)
                        {
                            if (reloj.Elapsed >= _cupo!.Espera || reloj.Elapsed >= espera)
                            {
                                throw _cupo.Agotado();
                            }
                            Monitor.Wait(_gate, ParticipanteCupo.Sondeo);
                            continue;
                        }
                        else if (_total < _max)
                        {
                            _total++;
                            _proximoIntento = Environment.TickCount64 + (long)ParticipanteCupo.Sondeo.TotalMilliseconds;
                        }
                        else
                        {
                            TimeSpan resta = espera - reloj.Elapsed;
                            if (resta <= TimeSpan.Zero)
                            {
                                string causa = $"pool lleno ({_max} conexiones en uso)";
                                throw new PoolDatosException("no se pudo obtener conexion del pool", new TimeoutException(causa));
                            }
                            Monitor.Wait(_gate, resta);
                            continue;
                        }
                    }
                    if (ociosa != null)
                    {
                        if (!ociosa.PorVencer)
                        {
                            return ociosa;
                        }
                        Cerrar(ociosa);
                        continue;
                    }
                    Fisica nueva;
                    string? permiso = null;
                    try
                    {
                        permiso = _cupo?.Tomar(); // antes de pedir credencial: no se emite en vano
                        if (_cupo != null)
                        {
                            lock (_gate)
                            {
                                _cupoLleno = permiso == null;
                                if (permiso == null)
                                {
                                    _total--;
                                }
                            }
                            if (permiso == null)
                            {
                                continue;
                            }
                        }
                        nueva = _fabrica(permiso);
                    }
                    catch (Exception e)
                    {
                        if (permiso != null && e is AperturaInciertaException)
                        {
                            _cupo!.Dudar(permiso);
                        }
                        else if (permiso != null)
                        {
                            _cupo!.Soltar(permiso);
                        }
                        lock (_gate)
                        {
                            _total--;
                            Monitor.PulseAll(_gate);
                        }
                        if (e is AperturaInciertaException { InnerException: { } causa })
                        {
                            ExceptionDispatchInfo.Capture(causa).Throw();
                        }
                        throw;
                    }
                    if (permiso != null)
                    {
                        try
                        {
                            _cupo!.Abierta(permiso);
                        }
                        catch
                        {
                            Cerrar(nueva);
                            throw;
                        }
                    }
                    lock (_gate)
                    {
                        _prestadas.Add(nueva);
                        if (!_retirado && !_cerrado)
                        {
                            return nueva;
                        }
                    }
                    Cerrar(nueva); // el pool se retiro mientras se abria
                }
            }

            /// <summary>Si no se puede dejar la sesion como nueva, la conexion no vuelve al pool.</summary>
            private bool Limpiar(Fisica f)
            {
                try
                {
                    Propagador.Revertir(f.Conexion);
                    return true;
                }
                catch (Exception)
                {
                    return false;
                }
            }

            /// <param name="usada">Paso por la aplicacion: hay que limpiar su sesion.</param>
            public void Devolver(Fisica f, bool usada = false)
            {
                if (_cupo != null && _cupo.OtroEspera && _cupo.DebeCeder(f.Permiso!, ociosa: false))
                {
                    Cerrar(f);
                    return;
                }
                if (usada && !_retirado && !f.PorVencer && !Limpiar(f))
                {
                    Cerrar(f);
                    return;
                }
                lock (_gate)
                {
                    if (!_cerrado && !_retirado && !f.PorVencer && f.Conexion.State == ConnectionState.Open
                        && _prestadas.Remove(f))
                    {
                        _idle.Push(f);
                        Monitor.PulseAll(_gate);
                        return;
                    }
                }
                Cerrar(f); // no-op si ya la cerro el drenaje
            }

            /// <summary>Renueva permisos y, si otro espera, cierra la ociosa mas antigua que nadie pidio desde el pulso anterior.</summary>
            public void PulsoCupo()
            {
                _cupo!.Pulso();
                Fisica? sobra = null;
                lock (_gate)
                {
                    if (_cupo.OtroEspera && _idle.Count > 0 && _idle.Last().VistaOciosa)
                    {
                        sobra = _idle.Last(); // el fondo de la pila
                        ReponerOciosas(_idle.Where(f => f != sobra));
                        _prestadas.Add(sobra); // apartada mientras se pregunta
                    }
                    foreach (Fisica f in _idle)
                    {
                        f.VistaOciosa = true;
                    }
                }
                if (sobra != null)
                {
                    if (_cupo.DebeCeder(sobra.Permiso!, ociosa: true))
                    {
                        Cerrar(sobra);
                    }
                    else
                    {
                        Devolver(sobra);
                    }
                }
            }

            /// <summary>Deja en la pila solo estas, en el mismo orden. Con el lock tomado.</summary>
            private void ReponerOciosas(IEnumerable<Fisica> siguen)
            {
                Fisica[] orden = siguen.Reverse().ToArray();
                _idle.Clear();
                foreach (Fisica f in orden)
                {
                    _idle.Push(f);
                }
            }

            /// <summary>
            /// Unico camino de cierre: libera el lugar, cierra la fisica fuera del lock y, si de verdad
            /// se cerro, suelta su credencial. Si no, queda anotada para que la rotacion la corte.
            /// </summary>
            /// <param name="enUso">La aplicacion la esta usando: no se le puede preguntar nada a la BD.</param>
            public void Cerrar(Fisica f, bool enUso = false)
            {
                if (!f.TomarCierre())
                {
                    return;
                }
                lock (_gate)
                {
                    _prestadas.Remove(f);
                    _total--;
                    Monitor.PulseAll(_gate);
                }
                // Hay drivers (MySqlConnector) que al cerrar esperan al servidor sin limite. Hilo propio: puede quedar
                // esperando a una BD congelada, y el permiso no se suelta hasta que la conexion cierre de verdad.
                Task.Factory.StartNew(() => CerrarFisica(f, enUso), CancellationToken.None, TaskCreationOptions.LongRunning,
                    TaskScheduler.Default).Wait(LimiteEspera);
            }

            private void CerrarFisica(Fisica f, bool enUso)
            {
                // Los drivers cierran sin quejarse aunque la red este cortada: que respondiera justo antes es la prueba.
                bool consta = f.Permiso == null || !_cupo!.Retiene || (!enUso && Responde(f.Conexion));
                try { f.Conexion.Dispose(); } catch { consta = false; }
                if (f.Permiso != null && consta && f.Conexion.State == ConnectionState.Closed)
                {
                    _cupo!.Soltar(f.Permiso);
                }
                else if (f.Permiso != null)
                {
                    _cupo!.Dudar(f.Permiso);
                }
                if (f.Uso != null && f.Conexion.State == ConnectionState.Closed)
                {
                    _alCerrar(f.Uso);
                }
            }

            private bool Responde(DbConnection cx)
            {
                try
                {
                    using DbCommand k = cx.CreateCommand();
                    k.CommandText = Descriptor.Motor == "ORACLE" ? "select 1 from dual" : "select 1";
                    k.CommandTimeout = 2;
                    k.ExecuteScalar();
                    return true;
                }
                catch (Exception)
                {
                    return false;
                }
            }

            /// <summary>Marca todas para no reusarse y cierra las ociosas; las prestadas, al devolverse.</summary>
            public void Reciclar()
            {
                lock (_gate)
                {
                    foreach (Fisica f in _idle.Concat(_prestadas))
                    {
                        f.Reciclar();
                    }
                }
                RetirarPorVencer();
            }

            /// <summary>Cierra las ociosas que estan por vencer (nadie las pediria a tiempo).</summary>
            public void RetirarPorVencer()
            {
                List<Fisica> vencidas;
                lock (_gate)
                {
                    vencidas = _idle.Where(f => f.PorVencer).ToList();
                    if (vencidas.Count == 0)
                    {
                        return;
                    }
                    ReponerOciosas(_idle.Where(f => !vencidas.Contains(f)));
                }
                vencidas.ForEach(f => Cerrar(f));
            }

            /// <summary>
            /// Retira la generacion: cierra las ociosas ya y las prestadas al devolverse. Cierra a la
            /// fuerza lo que quede si se exige, si vence el limite (cuando lo hay) o al cerrar la fuente.
            /// </summary>
            public void Drenar(TimeSpan? limite, TimeSpan intervalo, Func<bool> exigido, CancellationToken cancelar)
            {
                using CancellationTokenRegistration _ = cancelar.Register(() => { lock (_gate) { Monitor.PulseAll(_gate); } });
                var reloj = System.Diagnostics.Stopwatch.StartNew();
                foreach (Fisica f in VaciarOciosas(() => _retirado = true))
                {
                    Cerrar(f);
                }
                // Se pregunta fuera del lock: es una llamada de red.
                while (!cancelar.IsCancellationRequested && !(reloj.Elapsed >= limite) && !exigido())
                {
                    var ciclo = System.Diagnostics.Stopwatch.StartNew();
                    lock (_gate)
                    {
                        TimeSpan resta;
                        while (_total > 0 && !cancelar.IsCancellationRequested
                            && (resta = Menor(intervalo - ciclo.Elapsed, limite - reloj.Elapsed)) > TimeSpan.Zero)
                        {
                            Monitor.Wait(_gate, resta);
                        }
                        if (_total == 0)
                        {
                            return;
                        }
                    }
                }
                Fisica[] olvidadas;
                lock (_gate)
                {
                    olvidadas = _prestadas.ToArray();
                }
                foreach (Fisica f in olvidadas)
                {
                    Cerrar(f, enUso: true);
                }
            }

            public void Dispose()
            {
                foreach (Fisica f in VaciarOciosas(() => _cerrado = true))
                {
                    Cerrar(f);
                }
            }

            private static TimeSpan Menor(TimeSpan a, TimeSpan? b) => b is TimeSpan x && x < a ? x : a;

            private Fisica[] VaciarOciosas(Action marcar)
            {
                lock (_gate)
                {
                    marcar();
                    Fisica[] ociosas = _idle.ToArray();
                    _idle.Clear();
                    Monitor.PulseAll(_gate); // los que esperan pasan al pool vigente
                    return ociosas;
                }
            }

            private void ExigirVigente()
            {
                if (_cerrado)
                {
                    throw new ObjectDisposedException(nameof(PoolPorClave));
                }
                if (_retirado)
                {
                    throw new GeneracionRetiradaException();
                }
            }
        }

        /// <summary>
        /// Envoltura de prestamo: en Close/Dispose <b>devuelve</b> la conexion fisica al pool (no la
        /// cierra). Equivalente al proxy de conexion de HikariCP.
        /// </summary>
        internal sealed class ConexionAgrupada : DbConnection, IConexionCortable
        {
            private readonly DbConnection _inner;
            private readonly Fisica _fisica;
            private readonly PoolPorClave _pool;
            private int _devuelto;
            private DbTransaction? _tx;

            public ConexionAgrupada(Fisica fisica, PoolPorClave pool)
            {
                _fisica = fisica;
                _inner = fisica.Conexion;
                _pool = pool;
            }

            [System.Diagnostics.CodeAnalysis.AllowNull]
            public override string ConnectionString
            {
                get => _inner.ConnectionString;
                set => _inner.ConnectionString = value;
            }

            public override string Database => _inner.Database;
            public override string DataSource => _inner.DataSource;
            public override string ServerVersion => _inner.ServerVersion;
            public override ConnectionState State => Volatile.Read(ref _devuelto) == 1 ? ConnectionState.Closed : _inner.State;

            public override void ChangeDatabase(string databaseName) => _inner.ChangeDatabase(databaseName);

            public override void Open()
            {
                if (_inner.State != ConnectionState.Open)
                {
                    _inner.Open(); // el pool la entrega abierta; defensa idempotente
                }
            }

            public override void Close() => Devolver();

            /// <summary>Cierra la fisica aunque la aplicacion la este usando.</summary>
            public void Cortar()
            {
                if (Interlocked.Exchange(ref _devuelto, 1) == 0)
                {
                    _pool.Cerrar(_fisica, enUso: true);
                }
            }

            protected override DbTransaction BeginDbTransaction(IsolationLevel isolationLevel) =>
                _tx = _inner.BeginTransaction(isolationLevel);

            protected override DbCommand CreateDbCommand() => _inner.CreateCommand();

            protected override void Dispose(bool disposing)
            {
                if (disposing)
                {
                    Devolver();
                }
                base.Dispose(disposing);
            }

            private void Devolver()
            {
                if (Interlocked.Exchange(ref _devuelto, 1) == 1)
                {
                    return;
                }
                if (!DeshacerPendiente())
                {
                    _pool.Cerrar(_fisica);
                    return;
                }
                _pool.Devolver(_fisica, usada: true);
            }

            /// <summary>Deshace la transaccion que quedo sin terminar. Una BD que no responde no retiene a quien devuelve.</summary>
            private bool DeshacerPendiente()
            {
                try
                {
                    if (_tx?.Connection == null)
                    {
                        return true; // no hubo, o ya termino
                    }
                }
                catch (ObjectDisposedException)
                {
                    return true; // Npgsql lo dice asi
                }
                try
                {
                    return Task.Run(_tx.Dispose).Wait(LimiteEspera);
                }
                catch (AggregateException)
                {
                    return false;
                }
            }
        }
    }
}
