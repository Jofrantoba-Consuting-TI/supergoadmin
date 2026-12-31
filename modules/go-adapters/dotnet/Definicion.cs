using System;
using System.Collections.Concurrent;
using System.Data.Common;
using System.Diagnostics;
using System.Globalization;
using System.Security.Cryptography;
using System.Text;
using Jofrantoba.Go.Adapters.Valkey;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.Crypto;
using StackExchange.Redis;

namespace Jofrantoba.Go.Adapters.Definicion
{
    /// <summary>
    /// <see cref="IRepositorioDefinicionPool"/> sobre el PostgreSQL central (tablas en
    /// <c>sql/definiciones-pool.sql</c>).
    /// </summary>
    public sealed class RepositorioDefinicionPoolAdo : IRepositorioDefinicionPool
    {
        private const string SqlDefinicion = @"
SELECT p.id, f.motor, f.host, f.puerto, f.base_datos, p.modo_identidad, p.secreto_ref, p.tamano
  FROM go_definicion_pool p
  JOIN go_fuente f ON f.empresa = p.empresa AND f.fuente = p.fuente
  JOIN go_empresa e ON e.empresa = p.empresa
 WHERE p.empresa = @empresa AND p.fuente = @fuente AND p.rol = @rol AND p.activo AND f.activa AND e.activa";
        private const string SqlLimite =
            "SELECT limite_conexiones FROM go_fuente WHERE empresa = @empresa AND fuente = @fuente";
        private const string SqlServidor =
            "SELECT limite_conexiones FROM go_servidor WHERE motor = @motor AND host = lower(@host) AND puerto = @puerto";

        private readonly Func<DbConnection> _abrir;

        /// <param name="abrir">Devuelve una conexion <b>abierta</b> al PostgreSQL central.</param>
        public RepositorioDefinicionPoolAdo(Func<DbConnection> abrir)
        {
            _abrir = abrir;
        }

        public DefinicionPool? Definicion(string empresa, string fuente, string rol)
        {
            using DbConnection cx = _abrir();
            using DbCommand cmd = Comando(cx, SqlDefinicion, ("empresa", empresa), ("fuente", fuente), ("rol", rol));
            using DbDataReader r = cmd.ExecuteReader();
            return !r.Read() ? null : new DefinicionPool(
                new Descriptor(r.GetString(0), empresa, rol, r.GetString(1), r.GetString(2), r.GetInt32(3),
                    r.GetString(4), r.GetString(5), r.GetString(6), fuente), r.GetInt32(7));
        }

        public long? LimiteConexiones(string empresa, string fuente)
        {
            using DbConnection cx = _abrir();
            using DbCommand cmd = Comando(cx, SqlLimite, ("empresa", empresa), ("fuente", fuente));
            return (long?)cmd.ExecuteScalar();
        }

        public long? LimiteServidor(string motor, string host, int puerto)
        {
            using DbConnection cx = _abrir();
            using DbCommand cmd = Comando(cx, SqlServidor, ("motor", motor), ("host", host), ("puerto", puerto));
            return (long?)cmd.ExecuteScalar();
        }

        private static DbCommand Comando(DbConnection cx, string sql, params (string Nombre, object Valor)[] datos)
        {
            DbCommand cmd = cx.CreateCommand();
            cmd.CommandText = sql; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo o con nombres validados; los datos van como parametros
            foreach ((string nombre, object valor) in datos)
            {
                DbParameter p = cmd.CreateParameter();
                p.ParameterName = nombre;
                p.Value = valor;
                cmd.Parameters.Add(p);
            }
            return cmd;
        }
    }

    /// <summary>
    /// Cache en Valkey de las definiciones, compartida por todas las replicas (Java y .NET: mismas claves y
    /// formato). Un cambio en el origen se ve en 5 s como maximo.
    /// <para>Cada valor va <b>sellado y ligado a su clave</b>: quien pueda escribir en Valkey no puede desviar
    /// un pool a otro servidor. Si Valkey falla o el valor no abre, se consulta el origen.</para>
    /// </summary>
    public sealed class RepositorioDefinicionPoolValkey : IRepositorioDefinicionPool
    {
        private const char SEP = '\u001f';
        private static readonly TimeSpan Vigencia = TimeSpan.FromSeconds(5);

        private readonly IRepositorioDefinicionPool _origen;
        private readonly IDatabase _db;
        private readonly byte[] _kSeal;
        private readonly string _prefijo;

        public RepositorioDefinicionPoolValkey(IRepositorioDefinicionPool origen, IDatabase db, byte[] kSeal, string prefijo)
        {
            _origen = origen;
            _db = db;
            _kSeal = (byte[])kSeal.Clone();
            _prefijo = prefijo;
        }

        public DefinicionPool? Definicion(string empresa, string fuente, string rol)
        {
            string clave = _prefijo + empresa + ":pool:" + fuente + ":" + rol;
            // Con ':' en los nombres, dos pools distintos podrian compartir clave: se comprueba de quien es.
            if (Leer(clave) is string guardada && DeTexto(guardada) is DefinicionPool p
                && (p.Descriptor.Empresa, p.Descriptor.Fuente, p.Descriptor.Rol) == (empresa, fuente, rol))
            {
                return p;
            }
            DefinicionPool? d = _origen.Definicion(empresa, fuente, rol);
            if (d != null)
            {
                Guardar(clave, ATexto(d));
            }
            return d;
        }

        public long? LimiteConexiones(string empresa, string fuente) =>
            Limite(_prefijo + empresa + ":limite:" + fuente, () => _origen.LimiteConexiones(empresa, fuente));

        public long? LimiteServidor(string motor, string host, int puerto) =>
            Limite(_prefijo + Fuentes.AmbitoServidor(motor, host, puerto) + ":limite", () => _origen.LimiteServidor(motor, host, puerto));

        private long? Limite(string clave, Func<long?> delOrigen)
        {
            if (Leer(clave) is string guardado)
            {
                return long.Parse(guardado, CultureInfo.InvariantCulture);
            }
            long? n = delOrigen();
            if (n != null)
            {
                Guardar(clave, n.Value.ToString(CultureInfo.InvariantCulture));
            }
            return n;
        }

        private string? Leer(string clave)
        {
            try
            {
                RedisValue raw = _db.StringGet(clave);
                return raw.IsNull ? null : Abrir(_kSeal, clave, (byte[])raw!);
            }
            catch (Exception e)
            {
                Trace.TraceWarning("cache de definiciones no disponible; se consulta el origen: " + e.Message);
                return null;
            }
        }

        private void Guardar(string clave, string texto)
        {
            try
            {
                _db.StringSet(clave, Sellar(_kSeal, clave, RandomNumberGenerator.GetBytes(12), texto), Vigencia);
            }
            catch (Exception e)
            {
                Trace.TraceWarning("no se pudo guardar la definicion en la cache: " + e.Message);
            }
        }

        internal static byte[] Sellar(byte[] k, string clave, byte[] nonce, string texto)
        {
            byte[] aad = Encoding.UTF8.GetBytes(clave);
            return MarcoConcesion.Empaquetar(nonce, aad, GoSym1.Seal(k, nonce, aad, Encoding.UTF8.GetBytes(texto)));
        }

        /// <summary>Abre con la clave pedida, no con la que diga el valor: asi no sirve copiarlo de otra empresa.</summary>
        internal static string Abrir(byte[] k, string clave, byte[] raw)
        {
            MarcoConcesion.Desempaquetado d = MarcoConcesion.Desempaquetar(raw);
            return Encoding.UTF8.GetString(GoSym1.Open(k, d.Nonce, Encoding.UTF8.GetBytes(clave), d.Ciphertext));
        }

        internal static string ATexto(DefinicionPool p)
        {
            Descriptor d = p.Descriptor;
            return string.Join(SEP, d.IdDescriptor, d.Empresa, d.Rol, d.Motor, d.Host,
                d.Puerto.ToString(CultureInfo.InvariantCulture), d.BaseDatos, d.ModoIdentidad, d.SecretoRef,
                p.Tamano.ToString(CultureInfo.InvariantCulture), d.Fuente);
        }

        internal static DefinicionPool DeTexto(string s)
        {
            string[] p = s.Split(SEP);
            return new DefinicionPool(new Descriptor(p[0], p[1], p[2], p[3], p[4],
                int.Parse(p[5], CultureInfo.InvariantCulture), p[6], p[7], p[8], p[10]), int.Parse(p[9], CultureInfo.InvariantCulture));
        }
    }

    /// <summary>
    /// Limite de cada fuente de cada empresa, y de cada servidor, segun el plano de control, para <see cref="Cupo.ControlCuposValkey"/>. Se relee
    /// cada 5 s; si el origen falla sigue el ultimo conocido, y si no hay ninguno no se abren conexiones.
    /// </summary>
    public sealed class LimitesDefinidos
    {
        private const long RefrescoMs = 5000;

        private readonly IRepositorioDefinicionPool _definiciones;
        private readonly ConcurrentDictionary<string, (long Limite, long En)> _leidos = new();

        public LimitesDefinidos(IRepositorioDefinicionPool definiciones)
        {
            _definiciones = definiciones;
        }

        /// <param name="ambito">
        /// La empresa, el <see cref="Fuentes.AmbitoCupo"/> si no es su fuente principal, o el <see cref="Fuentes.AmbitoServidor"/>.
        /// </param>
        public long De(string ambito)
        {
            bool conocido = _leidos.TryGetValue(ambito, out (long Limite, long En) previo);
            if (conocido && Environment.TickCount64 - previo.En < RefrescoMs)
            {
                return previo.Limite;
            }
            long limite;
            try
            {
                limite = Definido(ambito);
            }
            catch (Exception) when (conocido)
            {
                limite = previo.Limite;
            }
            _leidos[ambito] = (limite, Environment.TickCount64);
            return limite;
        }

        private long Definido(string ambito)
        {
            if (Fuentes.DeAmbitoServidor(ambito) is var (motor, host, puerto))
            {
                return _definiciones.LimiteServidor(motor, host, puerto)
                    ?? throw new InvalidOperationException("el servidor no tiene limite de conexiones definido");
            }
            (string empresa, string fuente) = Fuentes.DeAmbitoCupo(ambito);
            return _definiciones.LimiteConexiones(empresa, fuente)
                ?? throw new InvalidOperationException("la fuente no tiene limite de conexiones definido");
        }
    }
}
