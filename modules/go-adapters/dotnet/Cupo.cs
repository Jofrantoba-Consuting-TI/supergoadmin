using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Linq;
using System.Threading;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using StackExchange.Redis;

namespace Jofrantoba.Go.Adapters.Cupo
{
    /// <summary>
    /// Cupo de conexiones <b>abiertas</b> por base de datos en todo el cluster (CR-G3-9, clave
    /// <c>go:{e}:cupo</c>). Cada conexion fisica lleva un permiso desde antes de abrirse hasta despues
    /// de cerrarse, tambien mientras esta ociosa: al escalar replicas o servicios de un mismo tenant,
    /// el total no supera el limite en la BD. <b>Fail-closed</b>: sin permiso no se abre.
    /// <para>Un <i>participante</i> es un pool. Los permisos vencen si no se renuevan: los de una
    /// replica caida se liberan solos, o quedan <b>inciertos</b> y siguen contando hasta comprobar el cierre
    /// (<see cref="ControlCuposValkey.ReteniendoInciertos"/>). Operaciones atomicas. Paridad con Java.</para>
    /// </summary>
    public interface IControlCupos
    {
        /// <summary>
        /// Toma un permiso. Si no hay, el participante queda anotado en espera por un momento, y quien
        /// tenga mas conexiones que el no puede adelantarsele.
        /// </summary>
        bool Adquirir(string empresa, string participante, string permiso);

        /// <summary>
        /// Extiende la vigencia de los permisos (puede ser ninguno); los perdidos se vuelven a anotar,
        /// porque sus conexiones siguen abiertas. <c>true</c> si otro espera un lugar o se supero el limite.
        /// </summary>
        bool Renovar(string empresa, string participante, IReadOnlyCollection<string> permisos);

        /// <summary>
        /// Pregunta si esta conexion debe cerrarse para dar su lugar a otro. Si es <c>true</c>, el permiso
        /// queda "cerrandose": cuenta hasta <see cref="Liberar"/>. <paramref name="ociosa"/>: se cede a
        /// cualquiera que espere; <paramref name="turnoCumplido"/>: se cede a quien no tiene ninguna.
        /// </summary>
        bool Ceder(string empresa, string participante, string permiso, bool ociosa, bool turnoCumplido);

        /// <summary>Devuelve el permiso, ya cerrada la conexion fisica. Idempotente.</summary>
        void Liberar(string empresa, string participante, string permiso);

        /// <summary>Devuelve un permiso con el que no se llego a abrir nada: su lugar queda libre en el acto.</summary>
        void Descartar(string empresa, string participante, string permiso) => Liberar(empresa, participante, permiso);

        /// <summary>
        /// Anota que sesion de BD se va a abrir con el permiso, para poder comprobar despues si se cerro. Va
        /// <b>antes</b> de abrir; si falla, no se abre.
        /// </summary>
        void Abriendo(string empresa, string participante, string permiso, SesionBd sesion) { }

        /// <summary>
        /// La sesion anotada con <see cref="Abriendo"/> ya esta abierta. <c>false</c> si mientras se abria se perdio el
        /// lugar: hay que cerrarla.
        /// </summary>
        bool Abierta(string empresa, string participante, string permiso) => true;

        /// <summary>
        /// <b>No se sabe</b> si la sesion sigue abierta en la BD: la apertura se corto a medias o el cierre fallo. Si el
        /// control retiene, el lugar sigue ocupado hasta comprobarlo; si no, se libera. Idempotente.
        /// </summary>
        void Dudoso(string empresa, string participante, string permiso) => Liberar(empresa, participante, permiso);

        /// <summary>
        /// La autoridad <b>releva</b> (fencing) a un participante: por ejemplo, cuando concilio que sus sesiones ya no
        /// estan. Desde ese momento no puede tomar, renovar ni abrir; sus permisos vencen y se concilian. Una instancia
        /// <b>nueva</b> del mismo participante, con generacion posterior, no se ve afectada. Idempotente.
        /// </summary>
        void Fencer(string empresa, string participante) { }

        /// <summary>Conserva los lugares cuya sesion no consta como cerrada? Solo asi el limite es una garantia.</summary>
        bool Retiene => false;

        /// <summary>Lo que le falta a este control para usarse en produccion; vacio = nada.</summary>
        IReadOnlyList<string> ProblemasProduccion() => new[] { "el control de cupos no es compartido por las replicas" };

        /// <summary>Conexiones contabilizadas: abiertas, abriendose o cerrandose.</summary>
        long EnUso(string empresa);

        /// <summary>Cuanto dura un permiso sin renovarse.</summary>
        TimeSpan Vigencia { get; }
    }

    /// <summary>
    /// Participacion de un pool en el cupo. <c>Espera</c>: cuanto espera una peticion a que haya lugar
    /// antes de fallar con <see cref="CupoAgotadoException"/>. <c>Servidor</c>: contador de cada servidor, que suma
    /// las bases de todas las empresas; null = sin ese limite.
    /// </summary>
    public sealed record OpcionesCupo(IControlCupos Control, TimeSpan Espera, IControlCupos? Servidor = null)
    {
        /// <summary>
        /// Agrega un limite por servidor de BD: cada conexion ocupa un lugar en su base y otro en su servidor. Con
        /// <see cref="Definicion.LimitesDefinidos"/> puede ser el mismo control de las bases.
        /// </summary>
        public OpcionesCupo ConLimitePorServidor(IControlCupos servidor) => this with { Servidor = servidor };

        /// <summary>Espera hasta 5 s: da tiempo a que otra replica ceda una conexion.</summary>
        public static OpcionesCupo PorDefecto(IControlCupos control) => new(control, TimeSpan.FromSeconds(5));
    }

    /// <summary>
    /// Sesion de BD que ocupa un permiso: con que usuario y en que base. Viaja a Valkey como texto, igual en Java y
    /// .NET. <c>YaAbierta</c> es false mientras se esta abriendo.
    /// </summary>
    public sealed record SesionBd(bool YaAbierta, string Usuario, string Empresa, string Fuente, string Rol, string Destino)
    {
        private const char SEP = '\u001f';

        public static SesionBd De(string usuario, Descriptor d) =>
            new(false, usuario, d.Empresa, d.Fuente, d.Rol, d.Destino);

        /// <summary>
        /// Como se anota en Valkey: la sesion y, al final, el participante que la abrio (P0-02), para que el
        /// conciliador sepa a quien relevar. Quien lea solo los seis primeros campos la entiende igual.
        /// </summary>
        internal string Texto(string participante) =>
            string.Join(SEP, YaAbierta ? "o" : "a", Usuario, Empresa, Fuente, Rol, Destino, participante);

        internal static SesionBd DeTexto(string s)
        {
            string[] p = s.Split(SEP);
            return new SesionBd(p[0] == "o", p[1], p[2], p[3], p[4], p[5]);
        }

        /// <summary>El participante anotado con la sesion; vacio si la anoto una version anterior, que no lo guardaba.</summary>
        internal static string ParticipanteDe(string s)
        {
            string[] p = s.Split(SEP);
            return p.Length > 6 ? p[6] : "";
        }
    }

    /// <summary>El cupo de la fuente, o el de su servidor, siguio lleno durante toda la espera (fail-closed).</summary>
    public sealed class CupoAgotadoException : Exception, ICupoAgotado
    {
        /// <param name="ambito">
        /// La empresa, el <see cref="Fuentes.AmbitoCupo"/> si no es su fuente principal, o el <see cref="Fuentes.AmbitoServidor"/>.
        /// </param>
        public CupoAgotadoException(string ambito) : base(Fuentes.DeAmbitoServidor(ambito) is var (_, host, puerto)
            ? $"cupo de conexiones agotado para el servidor {host}:{puerto}" : Mensaje(Fuentes.DeAmbitoCupo(ambito))) { }

        private static string Mensaje((string Empresa, string Fuente) de) =>
            "cupo de conexiones agotado para la empresa " + de.Empresa
                + (de.Fuente == Fuentes.Principal ? "" : ", fuente " + de.Fuente);
    }

    /// <summary>
    /// <see cref="IControlCupos"/> en memoria (un solo proceso), con las mismas reglas que
    /// <see cref="ControlCuposValkey"/>; los permisos no vencen porque no hay replicas que puedan caerse.
    /// Para dev/test.
    /// </summary>
    public sealed class ControlCuposEnMemoria : IControlCupos
    {
        private sealed class Cuenta
        {
            public readonly Dictionary<string, string> Permisos = new(); // permiso -> participante
            public readonly HashSet<string> Cerrando = new();
            public readonly Dictionary<string, long> Esperan = new();    // participante -> hasta cuando

            public int Total => Permisos.Count + Cerrando.Count;
            public int De(string participante) => Permisos.Values.Count(q => q == participante);
            public IEnumerable<string> Otros(string yo) => Esperan.Keys.Where(q => q != yo);
        }

        private readonly long _limite;
        private readonly Dictionary<string, Cuenta> _cuentas = new();

        public ControlCuposEnMemoria(long limite)
        {
            _limite = LimiteCupo.Exigir(limite);
        }

        public TimeSpan Vigencia => LimiteCupo.Vigencia;

        private Cuenta De(string empresa)
        {
            if (!_cuentas.TryGetValue(empresa, out Cuenta? c))
            {
                _cuentas[empresa] = c = new Cuenta();
            }
            long ahora = Environment.TickCount64;
            foreach (string q in c.Esperan.Where(e => e.Value <= ahora).Select(e => e.Key).ToArray())
            {
                c.Esperan.Remove(q);
            }
            return c;
        }

        public bool Adquirir(string empresa, string participante, string permiso)
        {
            lock (_cuentas)
            {
                Cuenta c = De(empresa);
                int mias = c.De(participante);
                if (c.Total + c.Otros(participante).Count(q => c.De(q) < mias) < _limite)
                {
                    c.Permisos[permiso] = participante;
                    c.Esperan.Remove(participante);
                    return true;
                }
                c.Esperan[participante] = Environment.TickCount64 + (long)LimiteCupo.AnotadoEnEspera.TotalMilliseconds;
                return false;
            }
        }

        public bool Renovar(string empresa, string participante, IReadOnlyCollection<string> permisos)
        {
            lock (_cuentas)
            {
                Cuenta c = De(empresa);
                foreach (string p in permisos)
                {
                    c.Permisos[p] = participante;
                }
                return c.Permisos.Count > _limite || c.Otros(participante).Any();
            }
        }

        public bool Ceder(string empresa, string participante, string permiso, bool ociosa, bool turnoCumplido)
        {
            lock (_cuentas)
            {
                Cuenta c = De(empresa);
                int mias = c.De(participante);
                int falta = c.Otros(participante).Count(q =>
                    ociosa || mias >= c.De(q) + 2 || (turnoCumplido && c.De(q) == 0));
                if (c.Permisos.Count <= _limite && falta <= _limite - c.Permisos.Count)
                {
                    return false;
                }
                c.Permisos.Remove(permiso);
                c.Cerrando.Add(permiso);
                return true;
            }
        }

        public void Liberar(string empresa, string participante, string permiso)
        {
            lock (_cuentas)
            {
                Cuenta c = De(empresa);
                c.Permisos.Remove(permiso);
                c.Cerrando.Remove(permiso);
            }
        }

        public long EnUso(string empresa)
        {
            lock (_cuentas)
            {
                return De(empresa).Total;
            }
        }
    }

    /// <summary>
    /// <see cref="IControlCupos"/> <b>de todo el cluster</b> sobre Valkey: un conjunto ordenado por
    /// empresa (<c>{prefijo}{empresa}:cupo</c>) cuyo puntaje es el vencimiento, con la hora de Valkey.
    /// Clave, formato y scripts son <b>los mismos que en Java</b>: replicas de ambos comparten el limite.
    /// Miembros: <c>p:{participante}|{permiso}</c> abierta o abriendose; <c>c:{permiso}</c> cerrandose, aun
    /// cuenta; <c>r:{permiso}</c> incierta: su replica dejo de responder, cuenta y no vence;
    /// <c>e:{participante}</c> alguien espera un lugar.
    /// <para>Un permiso vencido pasa a incierto si se anoto su sesion (<c>...:cupo:sesiones</c>, permiso a
    /// <see cref="SesionBd"/>). Lo libera <see cref="ConciliadorCupos"/> al comprobar el cierre, o vuelve a ser
    /// normal si la replica reaparece.</para>
    /// <para>Con Valkey caido no se abren conexiones nuevas; las abiertas siguen sirviendo y se vuelven a
    /// anotar al regresar.</para>
    /// </summary>
    public sealed class ControlCuposValkey : IControlCupos
    {
        /// <summary>El servidor de BD tarda un instante en retirar la sesion despues de que el cliente la cierra.</summary>
        private const long GraciaCierreMs = 200;

        // KEYS: 1 cupo, 2 sesiones, 3 ambitos con sesiones, 4 epoca, 5 relevos, 6 vencidos. ARGV: 1 participante, 2 limite.
        // Deja: n, cerrando, tiene[participante], esperan, mias. Quien llama deja de constar como vencido.
        private const string LuaContar = @"
local K, H, yo, limite = KEYS[1], KEYS[2], ARGV[1], tonumber(ARGV[2])
local t = redis.call('time')
local ahora = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
local function anotar(m, ms) return redis.call('zadd', K, string.format('%.0f', ahora + tonumber(ms)), m) end
local function caducar(ms)
  if redis.call('hlen', H) > 0 then redis.call('persist', K) else redis.call('pexpire', K, ms); redis.call('del', KEYS[6]) end
end
for _, m in ipairs(redis.call('zrangebyscore', K, '-inf', string.format('%.0f', ahora))) do
  local quien, permiso = string.match(m, '^p:([^|]*)|(.*)$')
  permiso = permiso or string.match(m, '^c:(.*)$')
  if permiso and redis.call('hexists', H, permiso) == 1 then
    redis.call('zadd', K, '+inf', 'r:' .. permiso)
    if quien then redis.call('hset', KEYS[6], quien, '1') end
  end
end
redis.call('zremrangebyscore', K, '-inf', string.format('%.0f', ahora))
if yo ~= '' then redis.call('hdel', KEYS[6], yo) end
local n, cerrando, tiene, esperan = 0, 0, {}, {}
for _, m in ipairs(redis.call('zrange', K, 0, -1)) do
  local tipo, quien = string.match(m, '^(%a):([^|]*)')
  if tipo == 'e' then
    if quien ~= yo then esperan[#esperan + 1] = quien end
  else
    n = n + 1
    if tipo == 'c' then cerrando = cerrando + 1 elseif tipo == 'p' then tiene[quien] = (tiene[quien] or 0) + 1 end
  end
end
local mias = tiene[yo] or 0
";

        // ARGV: 3 permiso, 4 vigencia, 5 cuanto dura la anotacion en espera, 6 con retencion, 7 generacion.
        //  -1: en cuarentena. -2: este participante fue relevado (su generacion quedo atras): no abre.
        private const string LuaAdquirir = LuaContar + @"
local relevo = redis.call('hget', KEYS[5], yo)
if relevo and tonumber(ARGV[7]) < tonumber(relevo) then return -2 end
if ARGV[6] == '1' then
  local desde = redis.call('get', KEYS[4])
  if not desde then
    desde = string.format('%.0f', ahora + tonumber(ARGV[4]))
    redis.call('set', KEYS[4], desde)
  end
  if ahora < tonumber(desde) then return -1 end
end
local antes = 0
for _, q in ipairs(esperan) do if (tiene[q] or 0) < mias then antes = antes + 1 end end
local concede = n + antes < limite
if concede then
  anotar('p:' .. yo .. '|' .. ARGV[3], ARGV[4])
  redis.call('zrem', K, 'e:' .. yo)
else
  anotar('e:' .. yo, ARGV[5])
end
if concede or redis.call('pttl', K) < tonumber(ARGV[5]) then caducar(tonumber(ARGV[4]) * 2) end
return concede and 1 or 0
";

        // ARGV: 3 vigencia, 4 ambito, 5 generacion, 6.. permiso y sesion (vacia si no se anota).
        //  -1: este participante fue relevado, no reanota nada.
        private const string LuaRenovar = LuaContar + @"
local relevo = redis.call('hget', KEYS[5], yo)
if relevo and tonumber(ARGV[5]) < tonumber(relevo) then return -1 end
for i = 6, #ARGV, 2 do
  local p, s = 'p:' .. yo .. '|' .. ARGV[i], ARGV[i + 1]
  if string.sub(s, 1, 1) ~= 'a' or redis.call('zscore', K, p) or redis.call('zscore', K, 'r:' .. ARGV[i]) then
    n = n + anotar(p, ARGV[3]) - redis.call('zrem', K, 'r:' .. ARGV[i])
    if s ~= '' then
      redis.call('hset', H, ARGV[i], s)
      redis.call('sadd', KEYS[3], ARGV[4])
    end
  end
end
if #ARGV > 5 then caducar(tonumber(ARGV[3]) * 2) end
return (#esperan > 0 or n - cerrando > limite) and 1 or 0
";

        // ARGV: 3 permiso, 4 ociosa, 5 turno cumplido, 6 vigencia. No cede si ya hay lugares para todos.
        private const string LuaCeder = LuaContar + @"
local falta = 0
for _, q in ipairs(esperan) do
  local suyas = tiene[q] or 0
  if ARGV[4] == '1' or mias >= suyas + 2 or (ARGV[5] == '1' and suyas == 0) then falta = falta + 1 end
end
local abiertas = n - cerrando
if abiertas <= limite and falta <= limite - abiertas then return 0 end
redis.call('zrem', K, 'p:' .. yo .. '|' .. ARGV[3])
anotar('c:' .. ARGV[3], ARGV[6])
return 1
";

        // ARGV: 3 permiso, 4 gracia, 5 vigencia.
        private const string LuaLiberar = LuaContar + @"
redis.call('hdel', H, ARGV[3])
if redis.call('zrem', K, 'p:' .. yo .. '|' .. ARGV[3], 'c:' .. ARGV[3], 'r:' .. ARGV[3]) > 0 then
  anotar('c:' .. ARGV[3], ARGV[4])
end
if redis.call('pttl', K) < 0 then caducar(tonumber(ARGV[5]) * 2) end
return 1
";

        // ARGV: 3 permiso.
        private const string LuaDescartar = LuaContar + @"return redis.call('zrem', K, 'p:' .. yo .. '|' .. ARGV[3])";

        // ARGV: 3 permiso, 4 sesion, 5 ambito, 6 generacion. Si el permiso vencio o el participante fue relevado, no abre.
        private const string LuaAbriendo = LuaContar + @"
local relevo = redis.call('hget', KEYS[5], yo)
if relevo and tonumber(ARGV[6]) < tonumber(relevo) then return 0 end
if not redis.call('zscore', K, 'p:' .. yo .. '|' .. ARGV[3]) then return 0 end
redis.call('hset', H, ARGV[3], ARGV[4])
redis.call('sadd', KEYS[3], ARGV[5])
redis.call('persist', K)
return 1
";

        // ARGV: 3 permiso, 4 sesion.
        private const string LuaAbierta = LuaContar + @"
if redis.call('hexists', H, ARGV[3]) == 0 then return 0 end
redis.call('hset', H, ARGV[3], ARGV[4])
return 1
";

        // ARGV: 3 permiso, 4 sesion, 5 ambito, 6 generacion. Un participante relevado solo conserva lugares que aun tenga:
        //  no vuelve a ocupar uno que el conciliador ya devolvio.
        private const string LuaDudoso = LuaContar + @"
local relevo = redis.call('hget', KEYS[5], yo)
if relevo and tonumber(ARGV[6]) < tonumber(relevo) and not redis.call('zscore', K, 'p:' .. yo .. '|' .. ARGV[3])
    and not redis.call('zscore', K, 'c:' .. ARGV[3]) and not redis.call('zscore', K, 'r:' .. ARGV[3]) then
  return 0
end
redis.call('zrem', K, 'p:' .. yo .. '|' .. ARGV[3], 'c:' .. ARGV[3])
redis.call('zadd', K, '+inf', 'r:' .. ARGV[3])
redis.call('hset', H, ARGV[3], ARGV[4])
redis.call('sadd', KEYS[3], ARGV[5])
redis.call('persist', K)
return 1
";

        // ARGV: 3 ambito. Devuelve permiso, tipo y sesion de cada una; una sesion sin permiso cuenta como incierta.
        private const string LuaSesiones = LuaContar + @"
local tipos = {}
for _, m in ipairs(redis.call('zrange', K, 0, -1)) do
  local tipo, resto = string.match(m, '^(%a):(.*)$')
  if tipo == 'p' then tipos[string.match(resto, '|(.*)$')] = tipo elseif tipo ~= 'e' then tipos[resto] = tipo end
end
local h, r = redis.call('hgetall', H), {}
for i = 1, #h, 2 do
  if not tipos[h[i]] then tipos[h[i]] = 'r'; redis.call('zadd', K, '+inf', 'r:' .. h[i]) end
  r[#r + 1] = h[i]; r[#r + 1] = tipos[h[i]]; r[#r + 1] = h[i + 1]
end
if #h == 0 then redis.call('srem', KEYS[3], ARGV[3]) end
return r
";

        // ARGV: 3 vigencia, 4 generacion para relevar, 5.. permiso y participante. Solo libera los que siguen inciertos.
        //  En el mismo paso releva (P0-02) a cada participante de los liberados que dejo de renovar (consta como vencido)
        //  y no tiene permisos vigentes ni espera: si reaparece, no vuelve a ocupar esos lugares. Devuelve libres y relevados.
        private const string LuaLiberarInciertos = LuaContar + @"
local espera = {}
for _, q in ipairs(esperan) do espera[q] = true end
local libres, vistos, relevados = 0, {}, {}
for i = 5, #ARGV, 2 do
  local q = ARGV[i + 1]
  if redis.call('zrem', K, 'r:' .. ARGV[i]) == 1 then
    redis.call('hdel', H, ARGV[i])
    libres = libres + 1
    if q ~= '' and not vistos[q] then
      vistos[q] = true
      if not tiene[q] and not espera[q] and redis.call('hexists', KEYS[6], q) == 1 then
        redis.call('hset', KEYS[5], q, ARGV[4])
        redis.call('hdel', KEYS[6], q)
        relevados[#relevados + 1] = q
      end
    end
  end
end
if redis.call('pttl', K) == -1 then caducar(tonumber(ARGV[3]) * 2) end
table.insert(relevados, 1, libres)
return relevados
";

        private const string LuaContadas = LuaContar + @"return n";

        // ARGV: 3 nueva generacion, mayor que cualquiera vigente. Releva al participante ARGV[1]: sus anotaciones vencen.
        private const string LuaFencer = @"redis.call('hset', KEYS[5], ARGV[1], ARGV[3]); return 1";

        private readonly IDatabase _db;
        private readonly Func<string, long> _limites;
        private readonly string _prefijo;
        private readonly long _vigenciaMs;
        private readonly bool _retiene;
        private readonly bool _limiteFijo;
        private readonly ConcurrentDictionary<(string, string), SesionBd> _sesiones = new(); // las de esta replica
        private readonly object _genLock = new();
        private long _generacion; // de esta instancia; una posterior (mayor) releva a una anterior

        /// <param name="vigencia">Lo que tarda en liberarse el cupo de una replica caida; 15 s si no se indica.</param>
        public ControlCuposValkey(IDatabase db, long limite, string prefijo, TimeSpan? vigencia = null)
            : this(db, _ => limite, prefijo, vigencia, false, true)
        {
            LimiteCupo.Exigir(limite);
        }

        /// <param name="limites">Limite de cada empresa; ver <see cref="Definicion.LimitesDefinidos"/>.</param>
        /// <param name="vigencia">Lo que tarda en liberarse el cupo de una replica caida; 15 s si no se indica.</param>
        public ControlCuposValkey(IDatabase db, Func<string, long> limites, string prefijo, TimeSpan? vigencia = null)
            : this(db, limites, prefijo, vigencia, false, false) { }

        /// <summary>
        /// Lo mismo, pero el lugar de una replica que deja de responder <b>no se libera a ciegas</b>: sigue ocupado
        /// hasta que <see cref="ConciliadorCupos"/> compruebe en la BD que su sesion se cerro. Sin un conciliador en
        /// marcha esos lugares no vuelven, y el cupo se va agotando.
        /// </summary>
        public ControlCuposValkey ReteniendoInciertos() => new(_db, _limites, _prefijo, Vigencia, true, _limiteFijo);

        private ControlCuposValkey(IDatabase db, Func<string, long> limites, string prefijo, TimeSpan? vigencia, bool retiene,
            bool limiteFijo)
        {
            _limiteFijo = limiteFijo;
            _retiene = retiene;
            _db = db;
            _limites = limites;
            _prefijo = prefijo;
            Vigencia = vigencia ?? LimiteCupo.Vigencia;
            if (Vigencia < TimeSpan.FromSeconds(1))
            {
                throw new ArgumentException("la vigencia de los permisos debe ser de al menos 1 s", nameof(vigencia));
            }
            _vigenciaMs = (long)Vigencia.TotalMilliseconds;
        }

        public TimeSpan Vigencia { get; }

        private long Evaluar(string lua, string empresa, string participante, params RedisValue[] resto) =>
            (long)Ejecutar(lua, empresa, participante, LimiteCupo.Exigir(_limites(empresa)), resto);

        private RedisResult Ejecutar(string lua, string empresa, string participante, long limite, params RedisValue[] resto)
        {
            string clave = _prefijo + empresa + ":cupo";
            return _db.ScriptEvaluate(lua,
                new RedisKey[] { clave, clave + ":sesiones", ClaveAmbitos, ClaveEpoca, clave + ":gen", clave + ":vencidos" },
                new RedisValue[] { participante, limite }.Concat(resto).ToArray());
        }

        /// <summary>
        /// La generacion de esta instancia, una sola vez, monotona en todo el cluster (Valkey INCR). Una instancia
        /// construida despues tiene una generacion mayor, asi que releva a las anteriores del mismo participante.
        /// </summary>
        private long Generacion()
        {
            if (Interlocked.Read(ref _generacion) != 0)
            {
                return _generacion;
            }
            lock (_genLock)
            {
                if (_generacion == 0)
                {
                    _generacion = (long)_db.StringIncrement(_prefijo + "cupos:gen-seq");
                }
                return _generacion;
            }
        }

        private string ClaveAmbitos => _prefijo + "cupos";
        private string ClaveEpoca => _prefijo + "cupos:epoca";

        /// <summary>
        /// Para operaciones: declara que ninguna aplicacion tiene conexiones abiertas, por ejemplo al estrenar un
        /// Valkey. Quita la espera de una vigencia que sigue a encontrarlo vacio. No borra lo que ya hubiera anotado.
        /// </summary>
        public void DeclararLibroNuevo() => _db.StringSet(ClaveEpoca, "0");

        public bool Retiene => _retiene;

        public IReadOnlyList<string> ProblemasProduccion()
        {
            var faltan = new List<string>();
            if (!_retiene)
            {
                faltan.Add("el cupo libera a ciegas los lugares de las replicas caidas (falta ReteniendoInciertos)");
            }
            if (_limiteFijo)
            {
                faltan.Add("el limite del cupo esta fijo en cada replica (falta LimitesDefinidos)");
            }
            string info = (string)_db.ScriptEvaluate("return redis.call('info', 'memory') .. redis.call('info', 'persistence')")!;
            if (!info.Contains("maxmemory_policy:noeviction"))
            {
                faltan.Add("Valkey puede desalojar claves del cupo (falta maxmemory-policy noeviction)");
            }
            if (!info.Contains("aof_enabled:1"))
            {
                faltan.Add("Valkey no guarda el cupo en disco (falta appendonly yes)");
            }
            return faltan;
        }

        public bool Adquirir(string empresa, string participante, string permiso)
        {
            long r = Evaluar(LuaAdquirir, empresa, participante, permiso, _vigenciaMs,
                (long)LimiteCupo.AnotadoEnEspera.TotalMilliseconds, _retiene ? 1 : 0, Generacion());
            if (r == -2)
            {
                System.Diagnostics.Trace.TraceWarning(
                    "este participante del cupo fue relevado: no se abre (lo hara una instancia nueva)");
            }
            else if (r < 0)
            {
                System.Diagnostics.Trace.TraceWarning(
                    "Valkey no tenia registro de cupos: no se abre hasta que las replicas anoten lo suyo");
            }
            return r == 1;
        }

        public bool Renovar(string empresa, string participante, IReadOnlyCollection<string> permisos)
        {
            long r = Evaluar(LuaRenovar, empresa, participante,
                new RedisValue[] { _vigenciaMs, empresa, Generacion() }.Concat(permisos.SelectMany(p =>
                    new RedisValue[] { p, _sesiones.TryGetValue((empresa, p), out SesionBd? s) ? s.Texto(participante) : "" })).ToArray());
            if (r == -1)
            {
                System.Diagnostics.Trace.TraceWarning(
                    "este participante del cupo fue relevado: sus permisos venceran y se conciliaran");
            }
            return r == 1;
        }

        public bool Ceder(string empresa, string participante, string permiso, bool ociosa, bool turnoCumplido) =>
            Evaluar(LuaCeder, empresa, participante, permiso, ociosa ? 1 : 0, turnoCumplido ? 1 : 0, _vigenciaMs) == 1;

        public void Liberar(string empresa, string participante, string permiso)
        {
            _sesiones.TryRemove((empresa, permiso), out _);
            Ejecutar(LuaLiberar, empresa, participante, 1, permiso, GraciaCierreMs, _vigenciaMs); // aunque no se sepa el limite
        }

        public void Descartar(string empresa, string participante, string permiso) =>
            Ejecutar(LuaDescartar, empresa, participante, 1, permiso);

        public void Abriendo(string empresa, string participante, string permiso, SesionBd sesion)
        {
            if (!_retiene)
            {
                return;
            }
            if ((long)Ejecutar(LuaAbriendo, empresa, participante, 1, permiso, sesion.Texto(participante), empresa, Generacion()) == 0)
            {
                throw new InvalidOperationException("el permiso de cupo vencio o el participante fue relevado antes de abrir la conexion");
            }
            _sesiones[(empresa, permiso)] = sesion;
        }

        public bool Abierta(string empresa, string participante, string permiso)
        {
            if (!_sesiones.TryGetValue((empresa, permiso), out SesionBd? s))
            {
                return true;
            }
            SesionBd abierta = s with { YaAbierta = true };
            if ((long)Ejecutar(LuaAbierta, empresa, participante, 1, permiso, abierta.Texto(participante)) == 0)
            {
                return false;
            }
            _sesiones.TryUpdate((empresa, permiso), abierta, s); // despues: hasta aqui, renovar no la recuperaria
            return true;
        }

        public void Dudoso(string empresa, string participante, string permiso)
        {
            if (!_sesiones.TryGetValue((empresa, permiso), out SesionBd? s)) // no retiene, o no se llego a anotar que se abriria
            {
                Liberar(empresa, participante, permiso);
                return;
            }
            Ejecutar(LuaDudoso, empresa, participante, 1, permiso, s.Texto(participante), empresa, Generacion());
            _sesiones.TryRemove((empresa, permiso), out _);
        }

        /// <summary>
        /// Una sesion anotada: <c>Incierta</c> si su replica dejo de responder; <c>Vigente</c> si la renueva.
        /// <c>Participante</c> es quien la abrio; vacio si la anoto una version anterior.
        /// </summary>
        internal sealed record Anotada(string Permiso, bool Vigente, bool Incierta, SesionBd Sesion, string Participante);

        /// <summary>Ambitos que tienen o tuvieron sesiones anotadas.</summary>
        internal string[] Ambitos() => _db.SetMembers(ClaveAmbitos).Select(m => (string)m!).ToArray();

        internal List<Anotada> Anotadas(string ambito) =>
            ((string[])Ejecutar(LuaSesiones, ambito, "", 1, ambito)!).Chunk(3)
                .Select(x => new Anotada(x[0], x[1] == "p", x[1] == "r", SesionBd.DeTexto(x[2]), SesionBd.ParticipanteDe(x[2])))
                .ToList();

        /// <summary><c>Relevados</c>: participantes relevados en el mismo paso (P0-02).</summary>
        internal readonly record struct Liberados(int Cuantos, string[] Relevados);

        /// <summary>
        /// Libera los lugares inciertos indicados, de permiso a participante, y releva en el mismo paso atomico a los
        /// participantes que dejaron de renovar y ya no tienen ningun permiso vigente ni esperan lugar (P0-02).
        /// </summary>
        internal Liberados LiberarInciertos(string ambito, IReadOnlyList<(string Permiso, string Participante)> permisos)
        {
            bool conParticipante = permisos.Any(x => !string.IsNullOrEmpty(x.Participante));
            RedisValue generacion = conParticipante ? (long)_db.StringIncrement(_prefijo + "cupos:gen-seq") : 0;
            RedisResult[] r = (RedisResult[])Ejecutar(LuaLiberarInciertos, ambito, "", 1,
                new RedisValue[] { _vigenciaMs, generacion }.Concat(permisos.SelectMany(x =>
                    new RedisValue[] { x.Permiso, x.Participante ?? "" })).ToArray())!;
            string[] relevados = r.Skip(1).Select(x => (string)x!).ToArray();
            if (relevados.Length > 0)
            {
                System.Diagnostics.Trace.TraceWarning(
                    $"participantes relevados en {ambito}: dejaron de renovar y sus sesiones ya no estan: {string.Join(", ", relevados)}");
            }
            return new Liberados((int)r[0], relevados);
        }

        public void Fencer(string empresa, string participante) =>
            // una generacion nueva, mayor que la de cualquier instancia viva de este participante: las releva a todas.
            Ejecutar(LuaFencer, empresa, participante, 1, (long)_db.StringIncrement(_prefijo + "cupos:gen-seq"));

        public long EnUso(string empresa) => Evaluar(LuaContadas, empresa, "");
    }

    internal static class LimiteCupo
    {
        public static readonly TimeSpan Vigencia = TimeSpan.FromSeconds(15);
        public static readonly TimeSpan AnotadoEnEspera = TimeSpan.FromMilliseconds(500);

        public static long Exigir(long limite) => limite >= 1
            ? limite
            : throw new ArgumentException("el limite de cupo debe ser >= 1", nameof(limite));
    }

    /// <summary>
    /// Un pool frente al cupo de su base y, si se configuro, al de su servidor: lleva sus permisos y los mantiene
    /// vigentes. El mismo permiso ocupa un lugar en cada uno.
    /// </summary>
    internal sealed class ParticipanteCupo
    {
        /// <summary>Cada cuanto debe llamarse a <see cref="Pulso"/>.</summary>
        public static readonly TimeSpan CadaPulso = TimeSpan.FromMilliseconds(250);
        /// <summary>Cada cuanto se vuelve a intentar con el cupo lleno.</summary>
        public static readonly TimeSpan Sondeo = TimeSpan.FromMilliseconds(50);
        /// <summary>Servicio minimo antes de ceder la ultima conexion, para no abrir y cerrar sin parar.</summary>
        private const long TurnoMs = 1000;

        private sealed class Ambito
        {
            public readonly IControlCupos Control;
            public readonly string Nombre;
            public volatile bool OtroEspera;

            public Ambito(IControlCupos control, string nombre)
            {
                Control = control;
                Nombre = nombre;
            }
        }

        private readonly Ambito[] _ambitos; // la base y, si hay limite, el servidor
        private readonly Descriptor _descriptor;
        private readonly string _id = Guid.NewGuid().ToString();
        private readonly ConcurrentDictionary<string, long> _permisos = new();  // permiso -> desde cuando
        private readonly ConcurrentDictionary<string, bool> _porSoltar = new(); // no se pudo avisar -> es dudosa?
        private readonly object _turno = new();
        private readonly double _cadaRenovacionMs;
        private long _renovado = Environment.TickCount64;
        private volatile Ambito _lleno;

        public ParticipanteCupo(OpcionesCupo opciones, Descriptor d)
        {
            Espera = opciones.Espera;
            _descriptor = d;
            _lleno = new Ambito(opciones.Control, Fuentes.AmbitoCupo(d.Empresa, d.Fuente));
            _ambitos = opciones.Servidor == null ? new[] { _lleno }
                : new[] { _lleno, new Ambito(opciones.Servidor, Fuentes.AmbitoServidor(d.Motor, d.Host, d.Puerto)) };
            _cadaRenovacionMs = _ambitos.Min(a => a.Control.Vigencia.TotalMilliseconds) / 3;
        }

        public TimeSpan Espera { get; }

        /// <summary>Otro participante espera un lugar (segun el ultimo pulso).</summary>
        public bool OtroEspera => _ambitos.Any(a => a.OtroEspera);

        /// <summary>El cupo lleno que impidio abrir la ultima vez.</summary>
        public CupoAgotadoException Agotado() => new(_lleno.Nombre);

        /// <summary>Un intento de tomar un permiso: un lugar en cada ambito, o en ninguno. null si alguno esta lleno.</summary>
        public string? Tomar()
        {
            string permiso = Guid.NewGuid().ToString();
            int tomados = 0;
            try
            {
                foreach (Ambito a in _ambitos)
                {
                    if (!a.Control.Adquirir(a.Nombre, _id, permiso))
                    {
                        _lleno = a;
                        return null;
                    }
                    tomados++;
                }
            }
            finally
            {
                if (tomados < _ambitos.Length)
                {
                    foreach (Ambito a in _ambitos.Take(tomados))
                    {
                        try
                        {
                            a.Control.Descartar(a.Nombre, _id, permiso);
                        }
                        catch (Exception e)
                        {
                            Avisar("no se pudo descartar un permiso de cupo; vencera solo", e);
                        }
                    }
                }
            }
            _permisos[permiso] = Environment.TickCount64;
            return permiso;
        }

        /// <summary>Va a abrir con este usuario de BD. Si no se puede anotar, falla y no se debe abrir.</summary>
        public void Abriendo(string permiso, string usuario)
        {
            SesionBd sesion = SesionBd.De(usuario, _descriptor);
            foreach (Ambito a in _ambitos)
            {
                a.Control.Abriendo(a.Nombre, _id, permiso, sesion);
            }
        }

        /// <summary>Importa comprobar que las conexiones se cerraron?</summary>
        public bool Retiene => _ambitos.Any(a => a.Control.Retiene);

        /// <summary>
        /// La conexion ya abrio: su turno cuenta desde aqui, para que una apertura lenta no lo consuma. Falla si el
        /// lugar se perdio mientras se abria, o si no se puede saber: hay que cerrarla.
        /// </summary>
        public void Abierta(string permiso)
        {
            _permisos[permiso] = Environment.TickCount64;
            foreach (Ambito a in _ambitos)
            {
                if (!a.Control.Abierta(a.Nombre, _id, permiso))
                {
                    throw new InvalidOperationException("el lugar en el cupo se perdio mientras se abria la conexion");
                }
            }
        }

        /// <summary>Debe cerrarse esta conexion para dar lugar a otro? Ante un fallo de Valkey, no.</summary>
        public bool DebeCeder(string permiso, bool ociosa)
        {
            if (!OtroEspera || !_permisos.TryGetValue(permiso, out long desde))
            {
                return false;
            }
            lock (_turno) // sin un pulso en medio que lo vuelva a anotar
            {
                bool turnoCumplido = Environment.TickCount64 - desde >= TurnoMs;
                foreach (Ambito a in _ambitos)
                {
                    try
                    {
                        if (a.OtroEspera && a.Control.Ceder(a.Nombre, _id, permiso, ociosa, turnoCumplido))
                        {
                            _permisos.TryRemove(permiso, out _);
                            return true;
                        }
                    }
                    catch (Exception e)
                    {
                        Avisar("no se pudo consultar si ceder una conexion", e);
                    }
                }
                return false;
            }
        }

        /// <summary>La conexion fisica ya se cerro. Si no se puede avisar, se reintenta en cada pulso.</summary>
        public void Soltar(string permiso) => Devolver(permiso, false);

        /// <summary>No se sabe si la conexion fisica sigue abierta: su lugar no se libera sin comprobarlo.</summary>
        public void Dudar(string permiso) => Devolver(permiso, true);

        private void Devolver(string permiso, bool dudosa)
        {
            lock (_turno)
            {
                _permisos.TryRemove(permiso, out _);
                if (!AvisarDevuelto(permiso, dudosa))
                {
                    _porSoltar[permiso] = dudosa;
                }
            }
        }

        private bool AvisarDevuelto(string permiso, bool dudosa)
        {
            try
            {
                foreach (Ambito a in _ambitos)
                {
                    if (dudosa)
                    {
                        a.Control.Dudoso(a.Nombre, _id, permiso);
                    }
                    else
                    {
                        a.Control.Liberar(a.Nombre, _id, permiso);
                    }
                }
                return true;
            }
            catch (Exception e)
            {
                Avisar("no se pudo devolver un permiso de cupo; se reintentara", e);
                return false;
            }
        }

        /// <summary>Renueva los permisos cuando toca y averigua si alguien espera.</summary>
        public void Pulso()
        {
            lock (_turno)
            {
                foreach ((string permiso, bool dudosa) in _porSoltar)
                {
                    if (!AvisarDevuelto(permiso, dudosa))
                    {
                        break; // Valkey sigue sin responder
                    }
                    _porSoltar.TryRemove(permiso, out _);
                }
                if (_permisos.IsEmpty)
                {
                    foreach (Ambito a in _ambitos) { a.OtroEspera = false; }
                    return;
                }
                long ahora = Environment.TickCount64;
                bool toca = ahora - _renovado >= _cadaRenovacionMs;
                string[] renovar = toca ? _permisos.Keys.ToArray() : Array.Empty<string>();
                bool todos = true;
                foreach (Ambito a in _ambitos)
                {
                    try
                    {
                        a.OtroEspera = a.Control.Renovar(a.Nombre, _id, renovar);
                    }
                    catch (Exception e)
                    {
                        a.OtroEspera = false;
                        todos = false;
                        Avisar("no se pudieron renovar los permisos de cupo", e);
                    }
                }
                if (toca && todos)
                {
                    _renovado = ahora;
                }
            }
        }

        private static void Avisar(string que, Exception e) =>
            System.Diagnostics.Trace.TraceWarning(que + ": " + e.Message);
    }

    /// <summary>
    /// Decide que pasa con los lugares de las replicas que dejaron de responder
    /// (<see cref="ControlCuposValkey.ReteniendoInciertos"/>): cuenta en la BD las sesiones de su usuario y libera solo
    /// los que <b>comprueba cerrados</b>. Ante cualquier duda, el lugar sigue ocupado.
    /// <para>Va en el plano de control, no en las aplicaciones: necesita la conexion administrativa del
    /// <see cref="ITerminadorSesiones"/>. Se pone en marcha con <see cref="Programar"/>; varias
    /// instancias no se estorban.</para>
    /// <para>Al devolver los lugares de un participante que <b>dejo de renovar</b> (se le vencio un permiso y no volvio
    /// a llamar), no tiene permisos vigentes ni espera lugar, lo <b>releva</b> en el mismo paso atomico
    /// (<see cref="IControlCupos.Fencer"/>, P0-02): si ese zombi reaparece, no toma, no renueva ni abre, y sus permisos
    /// viejos no resucitan. A un participante vivo no se le releva: el que renueva no consta como vencido, y el que
    /// quedo ocioso tras una conexion dudosa tampoco, porque nunca se le vencio nada. Una instancia nueva del mismo
    /// participante, con una generacion posterior, sigue operando.</para>
    /// <para>Con un usuario por conexion (credenciales de OpenBao) la comprobacion es exacta. Con un usuario compartido
    /// se liberan los que sobran: nunca quedan menos lugares ocupados que sesiones. Si ese usuario tambien se usa fuera
    /// de GO, o en otra base del mismo servidor, esas sesiones retienen lugares de mas.</para>
    /// </summary>
    public sealed class ConciliadorCupos
    {
        /// <summary><c>Retenidos</c>: lugares que siguen ocupados sin saber si su sesion se cerro.</summary>
        public readonly record struct Resultado(int Liberados, int Retenidos);

        private readonly ControlCuposValkey _control;
        private readonly IRepositorioDescriptor _descriptores;
        private readonly ITerminadorSesiones _sesiones;
        private readonly object _turno = new();
        private HashSet<(string, string)> _abriendoAntes = new();

        /// <param name="descriptores">De donde salen los servidores: lo anotado en Valkey no basta para conectarse como administrador.</param>
        public ConciliadorCupos(ControlCuposValkey control, IRepositorioDescriptor descriptores, ITerminadorSesiones sesiones)
        {
            _control = control;
            _descriptores = descriptores;
            _sesiones = sesiones;
        }

        /// <summary>Concilia cada <paramref name="cada"/> hasta que se cierre lo devuelto.</summary>
        public IDisposable Programar(TimeSpan cada)
        {
            Timer? reloj = null;
            reloj = new Timer(_ =>
            {
                try
                {
                    Conciliar();
                }
                catch (Exception e)
                {
                    System.Diagnostics.Trace.TraceWarning("no se pudieron conciliar los cupos; se reintentara: " + e.Message);
                }
                try { reloj!.Change(cada, Timeout.InfiniteTimeSpan); } catch (ObjectDisposedException) { /* se detuvo */ }
            });
            reloj.Change(TimeSpan.Zero, Timeout.InfiniteTimeSpan);
            return reloj;
        }

        /// <summary>Una pasada por todas las bases y servidores con lugares inciertos.</summary>
        public Resultado Conciliar()
        {
            lock (_turno)
            {
                int liberados = 0, retenidos = 0;
                var abriendo = new HashSet<(string, string)>();
                foreach (string ambito in _control.Ambitos())
                {
                    foreach (var g in _control.Anotadas(ambito).Where(a => a.Incierta).GroupBy(Grupo).ToArray())
                    {
                        int libres = 0;
                        try
                        {
                            libres = Conciliar(ambito, g.Key, g.ToArray(), abriendo);
                        }
                        catch (Exception e)
                        {
                            Avisar("no se pudo comprobar si se cerraron unas sesiones; siguen contando: " + e.Message);
                        }
                        liberados += libres;
                        retenidos += g.Count() - libres;
                    }
                }
                _abriendoAntes = abriendo;
                return new Resultado(liberados, retenidos);
            }
        }

        private int Conciliar(string ambito, (string, string) grupo, ControlCuposValkey.Anotada[] inciertas,
            HashSet<(string, string)> abriendo)
        {
            SesionBd una = inciertas[0].Sesion;
            Descriptor? d = _descriptores.Buscar(una.Empresa, una.Fuente, una.Rol);
            if (d == null || d.Destino != una.Destino)
            {
                Avisar($"la base de {una.Empresa}/{una.Fuente} ya no esta definida igual: hay {inciertas.Length} lugares sin comprobar");
                return 0;
            }
            HashSet<string> vigentesAntes = Vigentes(_control.Anotadas(ambito), grupo);
            int enLaBd = _sesiones.ContarPosibles(d, una.Usuario);
            List<ControlCuposValkey.Anotada> despues = _control.Anotadas(ambito);
            // Abiertas durante todo el conteo: esas sesiones ya tienen quien responda por ellas.
            int conDueno = Vigentes(despues, grupo).Count(vigentesAntes.Contains);
            Dictionary<string, ControlCuposValkey.Anotada> siguen = despues.Where(a => a.Incierta && Grupo(a) == grupo)
                .ToDictionary(a => a.Permiso);
            (string, string)[] libres = inciertas.Select(a => a.Permiso).Where(siguen.ContainsKey)
                .Where(p => siguen[p].Sesion.YaAbierta || !PrimeraVez((ambito, p), abriendo))
                .OrderBy(p => p, StringComparer.Ordinal) // en orden: dos conciliadores eligen los mismos
                .Take(Math.Max(0, conDueno + siguen.Count - enLaBd))
                .Select(p => (p, siguen[p].Participante)).ToArray(); // cada permiso con quien lo anoto
            return libres.Length == 0 ? 0 : _control.LiberarInciertos(ambito, libres).Cuantos;
        }

        /// <summary>Si se detuvo justo al abrir, la sesion podria aparecer un instante despues: se espera a otra pasada.</summary>
        private bool PrimeraVez((string, string) permiso, HashSet<(string, string)> abriendo)
        {
            abriendo.Add(permiso);
            return !_abriendoAntes.Contains(permiso);
        }

        private static (string, string) Grupo(ControlCuposValkey.Anotada a) => (a.Sesion.Usuario, a.Sesion.Destino);

        private static HashSet<string> Vigentes(List<ControlCuposValkey.Anotada> todas, (string, string) grupo) =>
            todas.Where(a => a.Vigente && a.Sesion.YaAbierta && Grupo(a) == grupo).Select(a => a.Permiso).ToHashSet();

        /// <summary>
        /// Libera <b>sin comprobar</b> los lugares inciertos de una base y los suyos en el servidor. Para un operador
        /// que ya verifico el cierre por su cuenta, por ejemplo si la base se dio de baja o cambio de servidor.
        /// Devuelve los liberados en la base.
        /// </summary>
        /// <param name="operador">Quien lo decide; queda en el log.</param>
        /// <param name="motivo">Como comprobo que ya no hay sesiones.</param>
        public int LiberarSinComprobar(string empresa, string fuente, string operador, string motivo)
        {
            if (string.IsNullOrWhiteSpace(operador) || string.IsNullOrWhiteSpace(motivo))
            {
                throw new ArgumentException("liberar sin comprobar exige quien lo decide y por que");
            }
            string ambitoBase = Fuentes.AmbitoCupo(empresa, fuente);
            int liberados = 0;
            foreach (string ambito in _control.Ambitos())
            {
                (string, string)[] suyos = _control.Anotadas(ambito)
                    .Where(a => a.Incierta && a.Sesion.Empresa == empresa && a.Sesion.Fuente == fuente)
                    .Select(a => (a.Permiso, a.Participante)).ToArray();
                int n = suyos.Length == 0 ? 0 : _control.LiberarInciertos(ambito, suyos).Cuantos;
                liberados += ambito == ambitoBase ? n : 0;
            }
            System.Diagnostics.Trace.TraceWarning($"{operador} libero sin comprobar {liberados} lugares de {empresa}/{fuente}: {motivo}");
            return liberados;
        }

        private static void Avisar(string que) => System.Diagnostics.Trace.TraceWarning(que);
    }
}
