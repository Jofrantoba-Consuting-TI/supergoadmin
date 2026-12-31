using System;
using System.Collections.Generic;
using System.Data.Common;
using System.Diagnostics;
using System.Linq;
using System.Net.Http;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using Jofrantoba.Go.Adapters.OpenBao;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using StackExchange.Redis;

namespace Jofrantoba.Go.Adapters.Rotacion
{
    /// <summary>
    /// Participacion de una replica en la rotacion. <c>Intervalo</c>: cada cuanto consulta la
    /// generacion vigente. <c>LimiteDrenaje</c>: tope <b>local</b> para cerrar a la fuerza las conexiones
    /// anteriores; null = sin tope: espera a que se devuelvan o a que el plano de control ordene el
    /// cierre. Un tope local prevalece sobre una rotacion sin forzar.
    /// </summary>
    public sealed record OpcionesRotacion(IRegistroGeneracion Registro, IRevocadorCredencial Revocador,
        string Replica, TimeSpan Intervalo, TimeSpan? LimiteDrenaje)
    {
        /// <summary>Consulta cada segundo y sin tope local: cuando forzar lo decide el plano de control.</summary>
        public static OpcionesRotacion PorDefecto(IRegistroGeneracion registro, IRevocadorCredencial revocador, string replica) =>
            new(registro, revocador, replica, TimeSpan.FromSeconds(1), null);
    }

    /// <summary>
    /// Registro <b>compartido entre replicas</b> sobre Valkey. Avanzar y registrar son scripts Lua: se
    /// serializan, asi que tras avanzar no entra ninguna credencial vieja. Mismas claves y formato que
    /// Java: replicas de ambos lenguajes comparten la rotacion.
    /// </summary>
    public sealed class RegistroGeneracionValkey : IRegistroGeneracion
    {
        private const char SEP = '\u001f';

        private const string LuaAvanzar =
            "local n = math.max(tonumber(redis.call('get', KEYS[1]) or '0') + 1, tonumber(ARGV[1])) " +
            "local s = string.format('%.0f', n) redis.call('set', KEYS[1], s) return s";

        private const string LuaRegistrar =
            "if tonumber(ARGV[1]) < tonumber(redis.call('get', KEYS[1]) or '0') then return 0 end " +
            "redis.call('hset', KEYS[2], ARGV[2], ARGV[3]) return 1";

        private const string LuaExigirCierre = // nunca retrocede
            "if tonumber(ARGV[1]) > tonumber(redis.call('get', KEYS[1]) or '0') then " +
            "redis.call('set', KEYS[1], ARGV[1]) end return 1";

        private readonly IDatabase _db;
        private readonly string _prefijo;

        public RegistroGeneracionValkey(IDatabase db, string prefijo)
        {
            _db = db;
            _prefijo = prefijo;
        }

        public long Actual(string empresa, string rol)
        {
            RedisValue v = _db.StringGet(Clave("gen", empresa, rol));
            return v.IsNull ? 0 : long.Parse(v.ToString());
        }

        public long Avanzar(string empresa, string rol) =>
            long.Parse(_db.ScriptEvaluate(LuaAvanzar, new[] { Clave("gen", empresa, rol) },
                new RedisValue[] { DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() }).ToString()!);

        public bool Registrar(CredencialEnUso u) =>
            (long)_db.ScriptEvaluate(LuaRegistrar,
                new[] { Clave("gen", u.Empresa, u.Rol), Clave("uso", u.Empresa, u.Rol) },
                new RedisValue[] { u.Generacion, u.Id, string.Join(SEP, u.Generacion, u.Usuario, u.LeaseId, u.Replica, u.Destino) }) == 1;

        public void Retirar(CredencialEnUso u) => _db.HashDelete(Clave("uso", u.Empresa, u.Rol), u.Id);

        public IReadOnlyList<CredencialEnUso> Anteriores(string empresa, string rol, long generacion)
        {
            var r = new List<CredencialEnUso>();
            foreach (HashEntry e in _db.HashGetAll(Clave("uso", empresa, rol)))
            {
                string[] p = e.Value.ToString().Split(SEP);
                long g = long.Parse(p[0]);
                if (g < generacion)
                {
                    r.Add(new CredencialEnUso(e.Name.ToString(), empresa, rol, g, p[1], p[2], p[3],
                        p.Length > 4 ? p[4] : "")); // una version anterior no lo anotaba
                }
            }
            return r;
        }

        public void ExigirCierre(string empresa, string rol, long generacion) =>
            _db.ScriptEvaluate(LuaExigirCierre, new[] { Clave("cierre", empresa, rol) }, new RedisValue[] { generacion });

        public long CierreExigido(string empresa, string rol)
        {
            RedisValue v = _db.StringGet(Clave("cierre", empresa, rol));
            return v.IsNull ? 0 : long.Parse(v.ToString());
        }

        public bool TomarTurno(string empresa, string rol, TimeSpan vigencia) =>
            _db.StringSet(Clave("turno", empresa, rol), "1", vigencia, When.NotExists);

        private RedisKey Clave(string tipo, string empresa, string rol) =>
            _prefijo + "rot:" + tipo + ":{" + empresa + SEP + rol + "}";
    }

    /// <summary>
    /// Revoca leases en OpenBao de forma <b>sincrona</b>: al volver, el usuario ya no existe en la BD.
    /// El token necesita <c>update</c> sobre <c>sys/leases/revoke</c>. El tope lo da HttpClient.Timeout.
    /// </summary>
    public sealed class RevocadorCredencialOpenBao : IRevocadorCredencial
    {
        private readonly string _baseUrl;
        private readonly string _token = "";         // fijo; vacio si se entra con certificado
        private readonly HttpClient _http;
        private readonly SesionOpenBao? _sesion;  // null si el token es fijo

        public RevocadorCredencialOpenBao(string baseUrl, string token, HttpClient http)
        {
            _baseUrl = baseUrl.TrimEnd('/');
            _token = token;
            _http = http;
        }

        /// <summary>Con el certificado de la aplicacion, sin token fijo.</summary>
        public RevocadorCredencialOpenBao(SesionOpenBao sesion)
        {
            _baseUrl = "";
            _sesion = sesion;
            _http = null!;
        }

        public void Revocar(string leaseId)
        {
            if (string.IsNullOrWhiteSpace(leaseId))
            {
                return; // credencial estatica: no hay lease
            }
            string? fallo = _sesion is null ? Pedir(_baseUrl, leaseId, _http, _token)
                : _sesion.Con(t => Pedir(t.Base, leaseId, t.Http, t.Valor));
            if (fallo != "")
            {
                throw new ProveedorCredencialOpenBao.CredencialOpenBaoException($"OpenBao respondio {fallo ?? "403"} al revocar un lease");
            }
        }

        /// <summary>Vacio si se revoco; el codigo si no; null si OpenBao no lo permite (403).</summary>
        private static string? Pedir(string direccion, string leaseId, HttpClient http, string token)
        {
            using var req = new HttpRequestMessage(HttpMethod.Put, direccion + "/v1/sys/leases/revoke")
            {
                Content = new StringContent(JsonSerializer.Serialize(new { lease_id = leaseId, sync = true }),
                    Encoding.UTF8, "application/json"),
            };
            req.Headers.Add("X-Vault-Token", token);
            try
            {
                using HttpResponseMessage resp = http.Send(req);
                if ((int)resp.StatusCode >= 500)
                {
                    throw new HttpRequestException($"OpenBao respondio {(int)resp.StatusCode}");
                }
                return resp.IsSuccessStatusCode ? "" : resp.StatusCode == System.Net.HttpStatusCode.Forbidden ? null : ((int)resp.StatusCode).ToString();
            }
            catch (Exception e) when (e is HttpRequestException or OperationCanceledException)
            {
                throw new ProveedorCredencialOpenBao.CredencialOpenBaoException("fallo al revocar el lease", e);
            }
        }
    }

    /// <summary>
    /// Corte de sesiones por ADO.NET en PostgreSQL, MySQL, SQL Server y Oracle, con una conexion
    /// <b>administrativa</b> abierta que aporta operaciones; no pasa por los pools de la aplicacion.
    /// </summary>
    public sealed class TerminadorSesionesAdoNet : ITerminadorSesiones
    {
        // El DDL no admite parametros: el nombre se valida antes de citarlo.
        private static readonly Regex UsuarioValido = new(@"\A[A-Za-z0-9_.$#-]{1,128}\z", RegexOptions.CultureInvariant);
        private static readonly TimeSpan EsperaCorte = TimeSpan.FromSeconds(5);

        private readonly Func<Descriptor, DbConnection> _abrirAdministrador;

        public TerminadorSesionesAdoNet(Func<Descriptor, DbConnection> abrirAdministrador)
        {
            _abrirAdministrador = abrirAdministrador;
        }

        public int Terminar(Descriptor d, string usuario)
        {
            Validar(usuario);
            using DbConnection c = _abrirAdministrador(d);
            Bloquear(c, d.Motor, usuario);
            var reloj = Stopwatch.StartNew();
            while (true) // terminar es asincrono en el motor: se repite hasta verlo en cero
            {
                Matar(c, d.Motor, Sesiones(c, d.Motor, usuario), () => Sesiones(c, d.Motor, usuario));
                int vivas = Sesiones(c, d.Motor, usuario).Count;
                if (vivas == 0 || reloj.Elapsed > EsperaCorte)
                {
                    return vivas;
                }
                Thread.Sleep(50);
            }
        }

        public int Contar(Descriptor d, string usuario)
        {
            Validar(usuario);
            using DbConnection c = _abrirAdministrador(d);
            return Sesiones(c, d.Motor, usuario).Count;
        }

        public int ContarPosibles(Descriptor d, string usuario)
        {
            Validar(usuario);
            using DbConnection c = _abrirAdministrador(d);
            // MySQL y SQL Server, sin permiso para ver sesiones ajenas, no fallan: devuelven cero.
            if (d.Motor == "MYSQL")
            {
                Lista(c, d.Motor, "select '1' from information_schema.innodb_trx limit 1", null); // exige PROCESS
            }
            else if (d.Motor == "SQLSERVER"
                && Lista(c, d.Motor, "select '1' where has_perms_by_name(null, null, 'VIEW SERVER STATE') = 1", null).Count == 0)
            {
                throw new InvalidOperationException("falta el permiso VIEW SERVER STATE para contar sesiones");
            }
            return Lista(c, d.Motor, d.Motor switch
            {
                "POSTGRESQL" => "with u as (select @p::text as n) select a.pid::text from pg_stat_activity a, u " +
                                "where a.usename = u.n or (a.usename is null and a.usesysid is not null " +
                                "and not exists (select 1 from pg_roles r where r.rolname = u.n))",
                "MYSQL" => "select cast(id as char) from information_schema.processlist where user = @p",
                "SQLSERVER" => "select cast(session_id as varchar(10)) from sys.dm_exec_sessions " +
                               "where upper(original_login_name) = upper(@p)",
                // Entra como app y figura como APP; una sesion KILLED sigue ahi hasta que se limpia.
                "ORACLE" => "select sid || ',' || serial# from v$session where upper(username) = upper(:p)",
                _ => throw new ArgumentException("motor no soportado: " + d.Motor),
            }, usuario).Count;
        }

        public int TerminarHuerfanas(Descriptor d)
        {
            string? sql = d.Motor switch
            {
                // Tras DROP ROLE la sesion sigue abierta, con un usesysid que ya no existe.
                "POSTGRESQL" => "select pid::text from pg_stat_activity where datname = current_database() " +
                                "and usesysid is not null and usesysid not in (select oid from pg_roles) and application_name = @p",
                "MYSQL" => "select cast(p.id as char) from information_schema.processlist p " +
                           "where p.user not in (select user from mysql.user) " +
                           "and p.id in (select processlist_id from performance_schema.session_connect_attrs " +
                           "where attr_name = 'program_name' and attr_value = @p)",
                _ => null, // SQL Server y Oracle no permiten borrar un usuario conectado
            };
            if (sql is null)
            {
                return 0;
            }
            using DbConnection c = _abrirAdministrador(d);
            string marca = Fuentes.MarcaSesion(d.Empresa, d.Fuente, d.Rol);
            List<string> ids = Lista(c, d.Motor, sql, marca);
            Matar(c, d.Motor, ids, () => Lista(c, d.Motor, sql, marca));
            return ids.Count;
        }

        private static void Bloquear(DbConnection c, string motor, string u)
        {
            switch (motor)
            {
                case "POSTGRESQL":
                    if (Lista(c, motor, "select rolname::text from pg_roles where rolname = @p", u).Count > 0)
                    {
                        Ejecutar(c, $"ALTER ROLE \"{u}\" NOLOGIN");
                    }
                    break;
                case "MYSQL":
                    foreach (string host in Lista(c, motor, "select host from mysql.user where user = @p", u))
                    {
                        Ejecutar(c, $"ALTER USER '{u}'@'{host.Replace("'", "''")}' ACCOUNT LOCK");
                    }
                    break;
                case "SQLSERVER":
                    if (Lista(c, motor, "select name from sys.sql_logins where name = @p", u).Count > 0)
                    {
                        Ejecutar(c, $"ALTER LOGIN [{u}] DISABLE");
                    }
                    break;
                case "ORACLE":
                    if (Lista(c, motor, "select username from all_users where username = :p", u).Count > 0)
                    {
                        Ejecutar(c, $"ALTER USER \"{u}\" ACCOUNT LOCK");
                    }
                    break;
                default:
                    throw new ArgumentException("motor no soportado: " + motor);
            }
        }

        private static List<string> Sesiones(DbConnection c, string motor, string u) => Lista(c, motor, motor switch
        {
            "POSTGRESQL" => "select pid::text from pg_stat_activity where usename = @p",
            "MYSQL" => "select cast(id as char) from information_schema.processlist where user = @p",
            "SQLSERVER" => "select cast(session_id as varchar(10)) from sys.dm_exec_sessions where original_login_name = @p",
            "ORACLE" => "select sid || ',' || serial# from v$session where username = :p and status <> 'KILLED'",
            _ => throw new ArgumentException("motor no soportado: " + motor),
        }, u);

        private static void Matar(DbConnection c, string motor, List<string> ids, Func<List<string>> vivas)
        {
            foreach (string id in ids)
            {
                try
                {
                    Ejecutar(c, motor switch
                    {
                        "POSTGRESQL" => $"select pg_terminate_backend({id})",
                        "MYSQL" or "SQLSERVER" => "KILL " + id,
                        _ => $"ALTER SYSTEM KILL SESSION '{id}' IMMEDIATE",
                    });
                }
                catch (DbException) when (!vivas().Contains(id))
                {
                    // termino por su cuenta entre la consulta y el corte
                }
            }
        }

        private static List<string> Lista(DbConnection c, string motor, string sql, string? parametro)
        {
            using DbCommand cmd = c.CreateCommand();
            cmd.CommandText = sql; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo o con nombres validados; los datos van como parametros
            if (parametro != null)
            {
                DbParameter p = cmd.CreateParameter();
                p.ParameterName = motor == "ORACLE" ? "p" : "@p";
                p.Value = parametro;
                cmd.Parameters.Add(p);
            }
            using DbDataReader rd = cmd.ExecuteReader();
            var r = new List<string>();
            while (rd.Read())
            {
                r.Add(rd.GetString(0).Trim());
            }
            return r;
        }

        private static void Ejecutar(DbConnection c, string sql)
        {
            using DbCommand cmd = c.CreateCommand();
            cmd.CommandText = sql; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo o con nombres validados; los datos van como parametros
            cmd.ExecuteNonQuery();
        }

        private static void Validar(string usuario)
        {
            if (usuario is null || !UsuarioValido.IsMatch(usuario))
            {
                throw new ArgumentException("nombre de usuario de BD no valido");
            }
        }
    }
}
