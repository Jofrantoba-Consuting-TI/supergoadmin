using System;
using System.Collections.Generic;
using System.Data.Common;
using System.Reflection;
using System.Threading;
using System.Threading.Tasks;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;

namespace Jofrantoba.Go.ControlPlane.Adaptador
{
    /// <summary>Falla al propagar o revertir la identidad (fail-closed).</summary>
    public sealed class PropagacionIdentidadException : Exception
    {
        public PropagacionIdentidadException(string msg, Exception causa) : base(msg, causa) { }
    }

    /// <summary>Utilidades comunes de los propagadores: ejecucion parametrizada y validacion fail-closed.</summary>
    internal static class PropagadorBase
    {
        public static string ExigirUsuarioFinal(Concesion? concesion)
        {
            string? usuarioFinal = concesion?.UsuarioFinal;
            if (string.IsNullOrWhiteSpace(usuarioFinal))
                throw new ArgumentException("usuarioFinal requerido (fail-closed)");
            return usuarioFinal!;
        }

        /// <summary>Lo que se espera a una BD que no responde: quien devuelve la conexion no debe quedar retenido.</summary>
        public const int LimiteSegundos = 5;

        /// <summary>Limpia la sesion; cualquier falla se informa igual, para que la conexion no vuelva al pool.</summary>
        public static void Limpiar(string motor, Action limpieza)
        {
            try
            {
                limpieza();
            }
            catch (Exception e)
            {
                throw new PropagacionIdentidadException("no se pudo limpiar la sesion" + motor, e);
            }
        }

        public static void EjecutarLote(DbConnection conexion, string lote, DbTransaction? tx = null)
        {
            using DbCommand cmd = conexion.CreateCommand();
            cmd.CommandText = lote; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo o con nombres validados; los datos van como parametros
            cmd.CommandTimeout = LimiteSegundos;
            cmd.Transaction = tx;
            cmd.ExecuteNonQuery();
        }

        /// <summary>Ejecuta <paramref name="sql"/> con parametros enlazados (sin concatenacion de SQL).</summary>
        public static void Ejecutar(DbConnection conexion, string mensajeError, string sql,
            params (string Nombre, object? Valor)[] parametros)
        {
            try
            {
                using DbCommand cmd = conexion.CreateCommand();
                cmd.CommandText = sql; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- SQL fijo o con nombres validados; los datos van como parametros
                foreach (var (nombre, valor) in parametros)
                {
                    DbParameter p = cmd.CreateParameter();
                    p.ParameterName = nombre;
                    p.Value = valor ?? DBNull.Value;
                    cmd.Parameters.Add(p);
                }
                cmd.ExecuteNonQuery();
            }
            catch (DbException e)
            {
                throw new PropagacionIdentidadException(mensajeError, e);
            }
        }
    }

    /// <summary>
    /// Adaptador Control-Out de <see cref="IPropagadorIdentidad"/> para <b>PostgreSQL</b>. Propaga la
    /// identidad a un GUC de sesion (<c>go.usuario_final</c>) que las politicas RLS leen con
    /// <c>current_setting('go.usuario_final')</c>. Nombre y valor van parametrizados (<c>set_config</c>):
    /// un usuarioFinal malicioso es un dato, nunca SQL. Fail-closed. Paridad con Java.
    /// </summary>
    public sealed class PropagadorIdentidadPostgres : IPropagadorIdentidad
    {
        /// <summary>DISCARD ALL, salvo que conserva las sentencias preparadas del driver.</summary>
        private const string Limpiar = "RESET SESSION AUTHORIZATION; RESET ALL; CLOSE ALL; UNLISTEN *; "
            + "SELECT pg_advisory_unlock_all(); DISCARD TEMP; DISCARD SEQUENCES";

        private const string Guc = "go.usuario_final";

        public DbConnection Aplicar(DbConnection conexion, Concesion concesion)
        {
            string usuarioFinal = PropagadorBase.ExigirUsuarioFinal(concesion);
            PropagadorBase.Ejecutar(conexion, "no se pudo propagar la identidad",
                "select set_config(@guc, @val, false)", ("guc", Guc), ("val", usuarioFinal));
            return conexion;
        }

        public void Revertir(DbConnection conexion) => PropagadorBase.Limpiar("", () =>
        {
            // Falla si ya hay una transaccion, tambien si se abrio con texto: entonces la conexion se cierra.
            DbTransaction tx = conexion.BeginTransaction();
            PropagadorBase.EjecutarLote(conexion, Limpiar, tx);
            tx.Commit();
            tx.Dispose(); // sin using: tras un fallo intentaria un ROLLBACK, que con la BD congelada espera mucho mas
        });
    }

    /// <summary>
    /// Adaptador Control-Out de <see cref="IPropagadorIdentidad"/> para <b>MySQL</b>. Propaga la
    /// identidad a una variable de sesion (<c>@go_usuario_final</c>) que vistas/triggers pueden leer.
    /// Mismo puerto que PostgreSQL; valor parametrizado; fail-closed. Paridad con Java.
    /// </summary>
    public sealed class PropagadorIdentidadMysql : IPropagadorIdentidad
    {
        public DbConnection Aplicar(DbConnection conexion, Concesion concesion)
        {
            string usuarioFinal = PropagadorBase.ExigirUsuarioFinal(concesion);
            PropagadorBase.Ejecutar(conexion, "no se pudo propagar la identidad (MySQL)",
                "SET @go_usuario_final = @val", ("val", usuarioFinal));
            return conexion;
        }

        public void Revertir(DbConnection conexion) => PropagadorBase.Limpiar(" (MySQL)", () =>
        {
            // COM_RESET_CONNECTION no existe en SQL: lo ofrece MySqlConnector, que este modulo no exige.
            MethodInfo? reiniciar = conexion.GetType().GetMethod("ResetConnectionAsync", new[] { typeof(CancellationToken) });
            if (reiniciar != null)
            {
                // El driver no atiende la cancelacion mientras espera al servidor: el limite se pone por fuera.
                Task reinicio = ((ValueTask)reiniciar.Invoke(conexion, new object[] { CancellationToken.None })!).AsTask();
                if (!reinicio.Wait(TimeSpan.FromSeconds(PropagadorBase.LimiteSegundos)))
                {
                    throw new TimeoutException("la BD no responde");
                }
                return;
            }
            PropagadorBase.EjecutarLote(conexion, "ROLLBACK");
            PropagadorBase.EjecutarLote(conexion, "SET @go_usuario_final = NULL");
        });
    }

    /// <summary>
    /// Adaptador Control-Out de <see cref="IPropagadorIdentidad"/> para <b>SQL Server</b>. Propaga la
    /// identidad a <c>SESSION_CONTEXT</c> via <c>sp_set_session_context</c>, que leen las politicas RLS
    /// con <c>SESSION_CONTEXT(N'go_usuario_final')</c>. Valor parametrizado; fail-closed. Paridad Java.
    /// </summary>
    public sealed class PropagadorIdentidadSqlServer : IPropagadorIdentidad
    {
        // sp_reset_connection no se puede llamar desde un cliente: se deshace a mano lo que se puede. Quedan
        // los bloqueos sp_getapplock de sesion, otras claves de SESSION_CONTEXT y otras opciones SET.
        private const string Limpiar = "IF @@TRANCOUNT > 0 ROLLBACK; "
            + "REVERT; IF SUSER_SNAME() <> ORIGINAL_LOGIN() THROW 50000, 'la sesion sigue con otra identidad', 1; "
            + "SET TRANSACTION ISOLATION LEVEL READ COMMITTED; SET LOCK_TIMEOUT -1; SET ROWCOUNT 0; SET XACT_ABORT OFF; "
            + "EXEC sp_set_session_context @key = N'go_usuario_final', @value = NULL; "
            + "DECLARE @s nvarchar(max) = N''; SELECT @s += N'DROP TABLE ' + QUOTENAME(n) + N';' FROM ("
            + "SELECT object_id, LEFT(p, LEN(p) - PATINDEX('%[^_]%', REVERSE(p)) + 1) n FROM ("
            + "SELECT object_id, LEFT(name, LEN(name) - 12) p FROM tempdb.sys.tables WHERE name LIKE '#%[_][_]%') a) b "
            + "WHERE OBJECT_ID(N'tempdb..' + QUOTENAME(n)) = object_id; EXEC (@s)";

        public DbConnection Aplicar(DbConnection conexion, Concesion concesion)
        {
            string usuarioFinal = PropagadorBase.ExigirUsuarioFinal(concesion);
            PropagadorBase.Ejecutar(conexion, "no se pudo propagar la identidad (SQL Server)",
                "EXEC sp_set_session_context @key = N'go_usuario_final', @value = @val", ("val", usuarioFinal));
            return conexion;
        }

        public void Revertir(DbConnection conexion) =>
            PropagadorBase.Limpiar(" (SQL Server)", () => PropagadorBase.EjecutarLote(conexion, Limpiar));
    }

    /// <summary>
    /// Adaptador Control-Out de <see cref="IPropagadorIdentidad"/> para <b>Oracle</b> (ADR-014, opcion c).
    /// Propaga la identidad al <b>client identifier</b> via <c>DBMS_SESSION.SET_IDENTIFIER</c>, que leen
    /// VPD/RAS y Unified Auditing con <c>SYS_CONTEXT('USERENV','CLIENT_IDENTIFIER')</c>. Valor enlazado
    /// (bind, sin concatenacion); fail-closed; se revierte con <c>CLEAR_IDENTIFIER</c> (GO-10). Paridad Java.
    /// </summary>
    public sealed class PropagadorIdentidadOracle : IPropagadorIdentidad
    {
        // Quedan los roles activados con SET ROLE, CURRENT_SCHEMA y las filas de tablas temporales de sesion.
        private const string Limpiar = "BEGIN ROLLBACK; DBMS_SESSION.CLEAR_IDENTIFIER(); "
            + "EXECUTE IMMEDIATE 'ALTER SESSION SET ISOLATION_LEVEL = READ COMMITTED'; "
            + "DBMS_SESSION.MODIFY_PACKAGE_STATE(DBMS_SESSION.REINITIALIZE); END;";

        public DbConnection Aplicar(DbConnection conexion, Concesion concesion)
        {
            string usuarioFinal = PropagadorBase.ExigirUsuarioFinal(concesion);
            PropagadorBase.Ejecutar(conexion, "no se pudo propagar la identidad (Oracle)",
                "BEGIN DBMS_SESSION.SET_IDENTIFIER(:id); END;", ("id", usuarioFinal));
            return conexion;
        }

        public void Revertir(DbConnection conexion) =>
            PropagadorBase.Limpiar(" (Oracle)", () => PropagadorBase.EjecutarLote(conexion, Limpiar));
    }

    /// <summary>
    /// <see cref="IPropagadorIdentidad"/> para aplicaciones con bases de <b>varios motores</b>: la fuente de
    /// datos toma el que corresponde al motor de cada pool. Paridad con Java.
    /// </summary>
    public sealed class PropagadorIdentidadMultimotor : IPropagadorIdentidad
    {
        private readonly Dictionary<string, IPropagadorIdentidad> _porMotor;

        /// <summary>PostgreSQL, MySQL, SQL Server y Oracle.</summary>
        public PropagadorIdentidadMultimotor() : this(new Dictionary<string, IPropagadorIdentidad>
        {
            ["POSTGRESQL"] = new PropagadorIdentidadPostgres(),
            ["MYSQL"] = new PropagadorIdentidadMysql(),
            ["SQLSERVER"] = new PropagadorIdentidadSqlServer(),
            ["ORACLE"] = new PropagadorIdentidadOracle(),
        }) { }

        public PropagadorIdentidadMultimotor(IReadOnlyDictionary<string, IPropagadorIdentidad> porMotor)
        {
            _porMotor = new Dictionary<string, IPropagadorIdentidad>(porMotor);
        }

        public IPropagadorIdentidad ParaMotor(string motor) => _porMotor.TryGetValue(motor, out IPropagadorIdentidad? p)
            ? p
            : throw new ArgumentException("sin propagador de identidad para el motor " + motor);

        public DbConnection Aplicar(DbConnection conexion, Concesion concesion) => throw SinMotor();

        public void Revertir(DbConnection conexion) => throw SinMotor();

        private static NotSupportedException SinMotor() => new("elija antes el motor con ParaMotor");
    }
}
