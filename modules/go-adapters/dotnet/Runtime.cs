using System;
using System.Data;
using System.Data.Common;
using System.Globalization;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;

namespace Jofrantoba.Go.Adapters.Runtime
{
    /// <summary>
    /// No se pudo provisionar o revocar una credencial <i>runtime-owned</i> (P0-04). Compartida por los proveedores y
    /// revocadores de todos los motores. Paridad con la excepción de Java.
    /// </summary>
    public sealed class CredencialRuntimeException : Exception
    {
        public CredencialRuntimeException(string mensaje, Exception? causa = null) : base(mensaje, causa) { }
    }

    /// <summary>
    /// Genera nombres de usuario y contraseñas efímeras para el perfil <i>runtime-owned</i> (P0-04). La contraseña se arma
    /// con un CSPRNG y un alfabeto alfanumérico: solo sirve para calcular el verificador (lo único que viaja al motor) y
    /// para probar la conexión, así que nunca se interpola en SQL.
    /// </summary>
    internal static class SecretoRuntime
    {
        private const string Alfa = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        private const string AlfaMinus = "abcdefghijklmnopqrstuvwxyz0123456789";
        private const string AlfaMayus = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";

        internal static char[] Secreto(int largo)
        {
            char[] s = new char[largo];
            for (int i = 0; i < largo; i++) s[i] = Alfa[RandomNumberGenerator.GetInt32(Alfa.Length)];
            return s;
        }

        internal static string UsuarioMinuscula(string prefijo, int n) => prefijo + Aleatorio(AlfaMinus, n);

        internal static string UsuarioMayuscula(string prefijo, int n) => prefijo + Aleatorio(AlfaMayus, n);

        private static string Aleatorio(string alfabeto, int n)
        {
            var b = new StringBuilder(n);
            for (int i = 0; i < n; i++) b.Append(alfabeto[RandomNumberGenerator.GetInt32(alfabeto.Length)]);
            return b.ToString();
        }
    }

    /// <summary>Utilidades ADO.NET comunes: abre la conexión admin y ejecuta DDL. Mantiene los proveedores sin driver concreto.</summary>
    internal static class AdminSql
    {
        internal static void Ejecutar(DbConnection c, string sql)
        {
            using DbCommand cmd = c.CreateCommand();
            cmd.CommandText = sql; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- DDL con identificador generado por el runtime o validado por patron; el motor no admite parametros en DDL
            cmd.ExecuteNonQuery();
        }
    }

    // ======================================================================================================
    // PostgreSQL — verificador SCRAM-SHA-256 (paridad con VerificadorScramSha256.java)
    // ======================================================================================================

    /// <summary>
    /// Calcula el verificador <b>SCRAM-SHA-256</b> de PostgreSQL. Lo que viaja al motor es el verificador, nunca la
    /// contraseña en claro (P0-04). Formato: {@code SCRAM-SHA-256$&lt;iter&gt;:&lt;b64(sal)&gt;$&lt;b64(StoredKey)&gt;:&lt;b64(ServerKey)&gt;}.
    /// </summary>
    internal static class VerificadorScramSha256
    {
        private const int Iteraciones = 4096;

        internal static string De(char[] password)
        {
            byte[] sal = RandomNumberGenerator.GetBytes(16);
            byte[] clave = Encoding.UTF8.GetBytes(new string(password));
            byte[] salted = Rfc2898DeriveBytes.Pbkdf2(clave, sal, Iteraciones, HashAlgorithmName.SHA256, 32);
            byte[] clientKey = HMACSHA256.HashData(salted, Encoding.UTF8.GetBytes("Client Key"));
            byte[] storedKey = SHA256.HashData(clientKey);
            byte[] serverKey = HMACSHA256.HashData(salted, Encoding.UTF8.GetBytes("Server Key"));
            return "SCRAM-SHA-256$" + Iteraciones + ":" + Convert.ToBase64String(sal)
                   + "$" + Convert.ToBase64String(storedKey) + ":" + Convert.ToBase64String(serverKey);
        }
    }

    /// <summary>
    /// Proveedor <i>runtime-owned</i> (P0-04) para PostgreSQL: el runtime genera la clave y crea el rol con
    /// {@code CREATE ROLE ... PASSWORD '&lt;verificador SCRAM&gt;'}. Paridad con el proveedor de Java. La conexión admin es un
    /// principal acotado; {@code SecretoRef} nombra el rol de grupo cuyos privilegios hereda.
    /// </summary>
    public sealed class ProveedorCredencialRuntimePostgres : IProveedorCredencial
    {
        internal static readonly Regex Nombre = new("^go_rt_[a-z0-9]{16}$", RegexOptions.CultureInvariant);
        private static readonly Regex RolBase = new("^[A-Za-z_][A-Za-z0-9_]{0,62}$", RegexOptions.CultureInvariant);

        private readonly Func<DbConnection> _admin;
        private readonly TimeSpan _ttl;
        private readonly int _limiteConexiones;

        public ProveedorCredencialRuntimePostgres(Func<DbConnection> admin, TimeSpan ttl, int limiteConexiones)
        {
            _admin = admin;
            _ttl = ttl;
            _limiteConexiones = limiteConexiones;
        }

        public CredencialEfimera Obtener(Descriptor descriptor)
        {
            if (!string.Equals(descriptor.Motor, "POSTGRESQL", StringComparison.OrdinalIgnoreCase))
                throw new CredencialRuntimeException("proveedor runtime-owned de PostgreSQL; motor=" + descriptor.Motor);
            string rolBase = descriptor.SecretoRef;
            if (rolBase is null || !RolBase.IsMatch(rolBase))
                throw new CredencialRuntimeException("rol de grupo inválido en secretoRef: " + rolBase);

            string usuario = SecretoRuntime.UsuarioMinuscula("go_rt_", 16);
            char[] clave = SecretoRuntime.Secreto(24);
            DateTimeOffset expira = DateTimeOffset.UtcNow.Add(_ttl);
            string hasta = expira.UtcDateTime.ToString("yyyy-MM-ddTHH:mm:ssZ", CultureInfo.InvariantCulture);
            try
            {
                string verificador = VerificadorScramSha256.De(clave);
                using DbConnection c = _admin();
                c.Open();
                using (DbTransaction tx = c.BeginTransaction())
                {
                    try
                    {
                        using (DbCommand cmd = c.CreateCommand())
                        {
                            cmd.Transaction = tx;
                            cmd.CommandText = "CREATE ROLE \"" + usuario + "\" LOGIN PASSWORD '" + verificador // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- DDL con identificador generado por el runtime o validado por patron; el motor no admite parametros en DDL
                                + "' VALID UNTIL '" + hasta + "' CONNECTION LIMIT " + _limiteConexiones;
                            cmd.ExecuteNonQuery();
                            cmd.CommandText = "GRANT \"" + rolBase + "\" TO \"" + usuario + "\""; // nosemgrep: csharp.lang.security.sqli.csharp-sqli.csharp-sqli -- DDL con identificador generado por el runtime o validado por patron; el motor no admite parametros en DDL
                            cmd.ExecuteNonQuery();
                        }
                        tx.Commit();
                    }
                    catch
                    {
                        tx.Rollback();
                        throw;
                    }
                }
                return new CredencialEfimera(usuario, clave, usuario, expira);
            }
            catch (DbException e)
            {
                Array.Clear(clave, 0, clave.Length);
                throw new CredencialRuntimeException("no se pudo provisionar el rol runtime-owned para " + descriptor.Destino, e);
            }
        }
    }

    /// <summary>Revoca una credencial runtime-owned de PostgreSQL por su leaseId (el nombre del rol). Paridad con Java.</summary>
    public sealed class RevocadorCredencialRuntimePostgres : IRevocadorCredencial
    {
        private readonly Func<DbConnection> _admin;

        public RevocadorCredencialRuntimePostgres(Func<DbConnection> admin) => _admin = admin;

        public void Revocar(string leaseId)
        {
            if (string.IsNullOrWhiteSpace(leaseId)) return;
            if (!ProveedorCredencialRuntimePostgres.Nombre.IsMatch(leaseId))
                throw new CredencialRuntimeException("nombre de rol no reconocido, no se borra: " + leaseId);
            try
            {
                using DbConnection c = _admin();
                c.Open();
                try
                {
                    AdminSql.Ejecutar(c, "ALTER ROLE \"" + leaseId + "\" NOLOGIN");
                }
                catch (DbException e) when (EsSqlState(e, "42704"))
                {
                    return; // ya se borró: idempotente
                }
                using (DbCommand cmd = c.CreateCommand())
                {
                    cmd.CommandText = "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = @u";
                    DbParameter p = cmd.CreateParameter();
                    p.ParameterName = "@u";
                    p.Value = leaseId;
                    cmd.Parameters.Add(p);
                    cmd.ExecuteNonQuery();
                }
                AdminSql.Ejecutar(c, "DROP ROLE IF EXISTS \"" + leaseId + "\"");
            }
            catch (DbException e)
            {
                throw new CredencialRuntimeException("no se pudo revocar el rol runtime-owned " + leaseId, e);
            }
        }

        private static bool EsSqlState(DbException e, string estado)
        {
            var prop = e.GetType().GetProperty("SqlState");
            return prop?.GetValue(e) as string == estado;
        }
    }

    // ======================================================================================================
    // MySQL — verificador caching_sha2_password (SHA-256 crypt, paridad con VerificadorCachingSha2.java)
    // ======================================================================================================

    internal static class VerificadorCachingSha2
    {
        internal const int Iteraciones = 5000;
        private const int SalChars = 20;
        private const string B64 = "./0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";

        /// <summary>Sal de 20 caracteres imprimibles del alfabeto crypt (MySQL trata la sal como texto).</summary>
        internal static byte[] Sal()
        {
            byte[] s = new byte[SalChars];
            for (int i = 0; i < SalChars; i++) s[i] = (byte)B64[RandomNumberGenerator.GetInt32(B64.Length)];
            return s;
        }

        /// <summary>Literal hexadecimal (sin 0x) del verificador, para {@code AS 0x&lt;...&gt;}.</summary>
        internal static string Hex(char[] password, byte[] sal)
        {
            byte[] p = Encoding.UTF8.GetBytes(new string(password));
            byte[] hash = Sha256Crypt(p, sal, Iteraciones); // 43 ASCII chars
            byte[] prefijo = Encoding.ASCII.GetBytes("$A$005$");
            byte[] todo = new byte[prefijo.Length + sal.Length + hash.Length];
            Buffer.BlockCopy(prefijo, 0, todo, 0, prefijo.Length);
            Buffer.BlockCopy(sal, 0, todo, prefijo.Length, sal.Length);
            Buffer.BlockCopy(hash, 0, todo, prefijo.Length + sal.Length, hash.Length);
            return Convert.ToHexString(todo);
        }

        internal static byte[] Sha256Crypt(byte[] P, byte[] S, int rondas)
        {
            using var md = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
            using var alt = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
            alt.AppendData(P); alt.AppendData(S); alt.AppendData(P);
            byte[] B = alt.GetHashAndReset();
            md.AppendData(P); md.AppendData(S);
            for (int i = P.Length; i > 0; i -= 32) md.AppendData(B, 0, Math.Min(32, i));
            for (int i = P.Length; i > 0; i >>= 1) { if ((i & 1) != 0) md.AppendData(B, 0, 32); else md.AppendData(P); }
            byte[] A = md.GetHashAndReset();
            for (int i = 0; i < P.Length; i++) alt.AppendData(P);
            byte[] dpTmp = alt.GetHashAndReset();
            byte[] DP = Estirar(dpTmp, P.Length);
            int veces = 16 + (A[0] & 0xFF);
            for (int i = 0; i < veces; i++) alt.AppendData(S);
            byte[] dsTmp = alt.GetHashAndReset();
            byte[] DS = Estirar(dsTmp, S.Length);
            byte[] C = A;
            for (int r = 0; r < rondas; r++)
            {
                if ((r & 1) != 0) md.AppendData(DP); else md.AppendData(C);
                if (r % 3 != 0) md.AppendData(DS);
                if (r % 7 != 0) md.AppendData(DP);
                if ((r & 1) != 0) md.AppendData(C); else md.AppendData(DP);
                C = md.GetHashAndReset();
            }
            return Base64(C);
        }

        private static byte[] Estirar(byte[] plantilla, int largo)
        {
            byte[] o = new byte[largo];
            for (int i = 0; i < largo; i++) o[i] = plantilla[i % plantilla.Length];
            return o;
        }

        private static byte[] Base64(byte[] c)
        {
            var sb = new StringBuilder(43);
            Tres(sb, c[0], c[10], c[20], 4);
            Tres(sb, c[21], c[1], c[11], 4);
            Tres(sb, c[12], c[22], c[2], 4);
            Tres(sb, c[3], c[13], c[23], 4);
            Tres(sb, c[24], c[4], c[14], 4);
            Tres(sb, c[15], c[25], c[5], 4);
            Tres(sb, c[6], c[16], c[26], 4);
            Tres(sb, c[27], c[7], c[17], 4);
            Tres(sb, c[18], c[28], c[8], 4);
            Tres(sb, c[9], c[19], c[29], 4);
            Tres(sb, 0, c[31], c[30], 3);
            return Encoding.ASCII.GetBytes(sb.ToString());
        }

        private static void Tres(StringBuilder sb, byte b2, byte b1, byte b0, int n)
        {
            int w = ((b2 & 0xFF) << 16) | ((b1 & 0xFF) << 8) | (b0 & 0xFF);
            for (int i = 0; i < n; i++) { sb.Append(B64[w & 0x3F]); w >>= 6; }
        }
    }

    /// <summary>Proveedor runtime-owned (P0-04) para MySQL 8 (caching_sha2_password). Paridad con Java.</summary>
    public sealed class ProveedorCredencialRuntimeMysql : IProveedorCredencial
    {
        internal static readonly Regex Nombre = new("^go_rt_[a-z0-9]{16}$", RegexOptions.CultureInvariant);
        private static readonly Regex RolBase = new("^[A-Za-z_][A-Za-z0-9_]{0,62}$", RegexOptions.CultureInvariant);

        private readonly Func<DbConnection> _admin;
        private readonly TimeSpan _ttl;
        private readonly int _limiteConexiones;

        public ProveedorCredencialRuntimeMysql(Func<DbConnection> admin, TimeSpan ttl, int limiteConexiones)
        {
            _admin = admin;
            _ttl = ttl;
            _limiteConexiones = limiteConexiones;
        }

        public CredencialEfimera Obtener(Descriptor descriptor)
        {
            if (!string.Equals(descriptor.Motor, "MYSQL", StringComparison.OrdinalIgnoreCase))
                throw new CredencialRuntimeException("proveedor runtime-owned de MySQL; motor=" + descriptor.Motor);
            string rolBase = descriptor.SecretoRef;
            if (rolBase is null || !RolBase.IsMatch(rolBase))
                throw new CredencialRuntimeException("rol de grupo inválido en secretoRef: " + rolBase);

            string usuario = SecretoRuntime.UsuarioMinuscula("go_rt_", 16);
            char[] clave = SecretoRuntime.Secreto(24);
            DateTimeOffset expira = DateTimeOffset.UtcNow.Add(_ttl);
            string hex = VerificadorCachingSha2.Hex(clave, VerificadorCachingSha2.Sal());
            try
            {
                using DbConnection c = _admin();
                c.Open();
                AdminSql.Ejecutar(c, "CREATE USER '" + usuario + "'@'%' IDENTIFIED WITH caching_sha2_password AS 0x" + hex
                    + " WITH MAX_USER_CONNECTIONS " + _limiteConexiones);
                try
                {
                    AdminSql.Ejecutar(c, "GRANT '" + rolBase + "' TO '" + usuario + "'@'%'");
                    AdminSql.Ejecutar(c, "SET DEFAULT ROLE ALL TO '" + usuario + "'@'%'");
                }
                catch
                {
                    AdminSql.Ejecutar(c, "DROP USER IF EXISTS '" + usuario + "'@'%'");
                    throw;
                }
                return new CredencialEfimera(usuario, clave, usuario, expira);
            }
            catch (DbException e)
            {
                Array.Clear(clave, 0, clave.Length);
                throw new CredencialRuntimeException("no se pudo provisionar el usuario runtime-owned para " + descriptor.Destino, e);
            }
        }
    }

    /// <summary>Revoca una credencial runtime-owned de MySQL. Paridad con Java.</summary>
    public sealed class RevocadorCredencialRuntimeMysql : IRevocadorCredencial
    {
        private const int YaNoExiste = 1396;
        private readonly Func<DbConnection> _admin;

        public RevocadorCredencialRuntimeMysql(Func<DbConnection> admin) => _admin = admin;

        public void Revocar(string leaseId)
        {
            if (string.IsNullOrWhiteSpace(leaseId)) return;
            if (!ProveedorCredencialRuntimeMysql.Nombre.IsMatch(leaseId))
                throw new CredencialRuntimeException("nombre de usuario no reconocido, no se borra: " + leaseId);
            try
            {
                using DbConnection c = _admin();
                c.Open();
                try
                {
                    AdminSql.Ejecutar(c, "ALTER USER '" + leaseId + "'@'%' ACCOUNT LOCK");
                }
                catch (DbException e) when (CodigoMysql(e) == YaNoExiste)
                {
                    return; // idempotente
                }
                CortarSesiones(c, leaseId);
                AdminSql.Ejecutar(c, "DROP USER IF EXISTS '" + leaseId + "'@'%'");
            }
            catch (DbException e)
            {
                throw new CredencialRuntimeException("no se pudo revocar el usuario runtime-owned " + leaseId, e);
            }
        }

        private static void CortarSesiones(DbConnection c, string usuario)
        {
            var ids = new System.Collections.Generic.List<long>();
            using (DbCommand cmd = c.CreateCommand())
            {
                cmd.CommandText = "SELECT id FROM information_schema.processlist WHERE user = @u";
                DbParameter p = cmd.CreateParameter();
                p.ParameterName = "@u";
                p.Value = usuario;
                cmd.Parameters.Add(p);
                using DbDataReader r = cmd.ExecuteReader();
                while (r.Read()) ids.Add(Convert.ToInt64(r.GetValue(0), CultureInfo.InvariantCulture));
            }
            foreach (long id in ids)
            {
                try { AdminSql.Ejecutar(c, "KILL CONNECTION " + id); }
                catch (DbException) { /* la sesión pudo cerrarse sola entre el SELECT y el KILL */ }
            }
        }

        private static int CodigoMysql(DbException e)
        {
            var prop = e.GetType().GetProperty("Number");
            return prop?.GetValue(e) is int n ? n : -1;
        }
    }

    // ======================================================================================================
    // SQL Server — verificador de login 0x0200 (SHA-512 + sal, paridad con VerificadorLoginSqlServer.java)
    // ======================================================================================================

    internal static class VerificadorLoginSqlServer
    {
        internal static string Hex(char[] password)
        {
            byte[] sal = RandomNumberGenerator.GetBytes(4);
            byte[] clave = Encoding.Unicode.GetBytes(new string(password)); // UTF-16LE
            byte[] h;
            using (var sha = SHA512.Create())
            {
                sha.TransformBlock(clave, 0, clave.Length, null, 0);
                sha.TransformFinalBlock(sal, 0, sal.Length);
                h = sha.Hash!;
            }
            byte[] todo = new byte[2 + 4 + 64];
            todo[0] = 0x02; todo[1] = 0x00;
            Buffer.BlockCopy(sal, 0, todo, 2, 4);
            Buffer.BlockCopy(h, 0, todo, 6, 64);
            return Convert.ToHexString(todo);
        }
    }

    /// <summary>Proveedor runtime-owned (P0-04) para SQL Server. leaseId = base⟂usuario. Paridad con Java.</summary>
    public sealed class ProveedorCredencialRuntimeSqlServer : IProveedorCredencial
    {
        internal const char Sep = '\u001f';
        internal static readonly Regex Nombre = new("^go_rt_[a-z0-9]{16}$", RegexOptions.CultureInvariant);
        private static readonly Regex RolBase = new("^[A-Za-z_][A-Za-z0-9_]{0,62}$", RegexOptions.CultureInvariant);
        private static readonly Regex Base = new("^[A-Za-z_][A-Za-z0-9_]{0,127}$", RegexOptions.CultureInvariant);

        private readonly Func<DbConnection> _admin;
        private readonly TimeSpan _ttl;

        public ProveedorCredencialRuntimeSqlServer(Func<DbConnection> admin, TimeSpan ttl)
        {
            _admin = admin;
            _ttl = ttl;
        }

        public CredencialEfimera Obtener(Descriptor descriptor)
        {
            if (!string.Equals(descriptor.Motor, "SQLSERVER", StringComparison.OrdinalIgnoreCase))
                throw new CredencialRuntimeException("proveedor runtime-owned de SQL Server; motor=" + descriptor.Motor);
            string rolBase = descriptor.SecretoRef;
            if (rolBase is null || !RolBase.IsMatch(rolBase))
                throw new CredencialRuntimeException("rol de base inválido en secretoRef: " + rolBase);
            string baseDatos = descriptor.BaseDatos;
            if (baseDatos is null || !Base.IsMatch(baseDatos))
                throw new CredencialRuntimeException("nombre de base inválido: " + baseDatos);

            string usuario = SecretoRuntime.UsuarioMinuscula("go_rt_", 16);
            char[] clave = SecretoRuntime.Secreto(24);
            DateTimeOffset expira = DateTimeOffset.UtcNow.Add(_ttl);
            string hex = VerificadorLoginSqlServer.Hex(clave);
            try
            {
                using DbConnection c = _admin();
                c.Open();
                string previa = c.Database;
                AdminSql.Ejecutar(c, "CREATE LOGIN [" + usuario + "] WITH PASSWORD = 0x" + hex + " HASHED, CHECK_POLICY = OFF");
                try
                {
                    c.ChangeDatabase(baseDatos);
                    AdminSql.Ejecutar(c, "CREATE USER [" + usuario + "] FOR LOGIN [" + usuario + "]");
                    AdminSql.Ejecutar(c, "ALTER ROLE [" + rolBase + "] ADD MEMBER [" + usuario + "]");
                }
                catch
                {
                    LimpiarParcial(c, baseDatos, usuario);
                    throw;
                }
                finally
                {
                    c.ChangeDatabase(previa);
                }
                return new CredencialEfimera(usuario, clave, baseDatos + Sep + usuario, expira);
            }
            catch (DbException e)
            {
                Array.Clear(clave, 0, clave.Length);
                throw new CredencialRuntimeException("no se pudo provisionar el login runtime-owned para " + descriptor.Destino, e);
            }
        }

        private static void LimpiarParcial(DbConnection c, string baseDatos, string usuario)
        {
            try { c.ChangeDatabase(baseDatos); AdminSql.Ejecutar(c, "DROP USER IF EXISTS [" + usuario + "]"); }
            catch (DbException) { /* el borrado del login cubre el resto */ }
            try
            {
                c.ChangeDatabase("master");
                AdminSql.Ejecutar(c, "IF EXISTS (SELECT 1 FROM sys.server_principals WHERE name = N'" + usuario + "') DROP LOGIN [" + usuario + "]");
            }
            catch (DbException) { /* nada más que hacer */ }
        }
    }

    /// <summary>Revoca una credencial runtime-owned de SQL Server (leaseId = base⟂usuario). Paridad con Java.</summary>
    public sealed class RevocadorCredencialRuntimeSqlServer : IRevocadorCredencial
    {
        private readonly Func<DbConnection> _admin;

        public RevocadorCredencialRuntimeSqlServer(Func<DbConnection> admin) => _admin = admin;

        public void Revocar(string leaseId)
        {
            if (string.IsNullOrWhiteSpace(leaseId)) return;
            int i = leaseId.IndexOf(ProveedorCredencialRuntimeSqlServer.Sep);
            if (i < 0) throw new CredencialRuntimeException("leaseId de SQL Server mal formado (falta base): " + leaseId);
            string baseDatos = leaseId.Substring(0, i);
            string usuario = leaseId.Substring(i + 1);
            if (!ProveedorCredencialRuntimeSqlServer.Nombre.IsMatch(usuario))
                throw new CredencialRuntimeException("nombre de usuario no reconocido, no se borra: " + usuario);
            try
            {
                using DbConnection c = _admin();
                c.Open();
                string previa = c.Database;
                c.ChangeDatabase("master");
                AdminSql.Ejecutar(c, "IF EXISTS (SELECT 1 FROM sys.server_principals WHERE name = N'" + usuario
                    + "') ALTER LOGIN [" + usuario + "] DISABLE");
                AdminSql.Ejecutar(c, "DECLARE @s nvarchar(max) = N''; "
                    + "SELECT @s = @s + N'KILL ' + CAST(session_id AS nvarchar(10)) + N';' "
                    + "FROM sys.dm_exec_sessions WHERE login_name = N'" + usuario + "'; IF LEN(@s) > 0 EXEC(@s)");
                try
                {
                    c.ChangeDatabase(baseDatos);
                    AdminSql.Ejecutar(c, "DROP USER IF EXISTS [" + usuario + "]");
                }
                catch (DbException) { /* la base pudo desaparecer */ }
                finally { c.ChangeDatabase("master"); }
                AdminSql.Ejecutar(c, "IF EXISTS (SELECT 1 FROM sys.server_principals WHERE name = N'" + usuario
                    + "') DROP LOGIN [" + usuario + "]");
                c.ChangeDatabase(previa);
            }
            catch (DbException e)
            {
                throw new CredencialRuntimeException("no se pudo revocar el login runtime-owned " + usuario, e);
            }
        }
    }

    // ======================================================================================================
    // Oracle — verificadores 11g S: y 12c T: (paridad con VerificadorOracle.java). PENDIENTE de certificar en 32 GB.
    // ======================================================================================================

    internal static class VerificadorOracle
    {
        private static readonly byte[] SufijoPbkdf2 = Encoding.ASCII.GetBytes("AUTH_PBKDF2_SPEEDY_KEY");
        private const int Iteraciones12c = 4096;

        internal static string Spare4(char[] password) => Verificador11g(password) + ";" + Verificador12c(password);

        internal static string Verificador11g(char[] password)
        {
            byte[] sal = RandomNumberGenerator.GetBytes(10);
            byte[] clave = Encoding.UTF8.GetBytes(new string(password));
            byte[] h;
            using (var sha1 = SHA1.Create())
            {
                sha1.TransformBlock(clave, 0, clave.Length, null, 0);
                sha1.TransformFinalBlock(sal, 0, sal.Length);
                h = sha1.Hash!;
            }
            return "S:" + Convert.ToHexString(h) + Convert.ToHexString(sal);
        }

        internal static string Verificador12c(char[] password)
        {
            byte[] sal = RandomNumberGenerator.GetBytes(16);
            byte[] salMasSufijo = new byte[sal.Length + SufijoPbkdf2.Length];
            Buffer.BlockCopy(sal, 0, salMasSufijo, 0, sal.Length);
            Buffer.BlockCopy(SufijoPbkdf2, 0, salMasSufijo, sal.Length, SufijoPbkdf2.Length);
            byte[] clave = Encoding.UTF8.GetBytes(new string(password));
            byte[] derivada = Rfc2898DeriveBytes.Pbkdf2(clave, salMasSufijo, Iteraciones12c, HashAlgorithmName.SHA512, 64);
            byte[] verificador;
            using (var sha512 = SHA512.Create())
            {
                sha512.TransformBlock(derivada, 0, derivada.Length, null, 0);
                sha512.TransformFinalBlock(sal, 0, sal.Length);
                verificador = sha512.Hash!;
            }
            return "T:" + Convert.ToHexString(verificador) + Convert.ToHexString(sal);
        }
    }

    /// <summary>
    /// Proveedor runtime-owned (P0-04) para Oracle. <b>Pendiente de certificar en el equipo de 32 GB</b>
    /// ({@code IDENTIFIED BY VALUES} no documentado; verificador 12c a validar contra instancia real). Paridad con Java.
    /// </summary>
    public sealed class ProveedorCredencialRuntimeOracle : IProveedorCredencial
    {
        internal static readonly Regex Nombre = new("^GO_RT_[A-Z0-9]{16}$", RegexOptions.CultureInvariant);
        private static readonly Regex RolBase = new("^[A-Za-z_][A-Za-z0-9_$#]{0,29}$", RegexOptions.CultureInvariant);

        private readonly Func<DbConnection> _admin;
        private readonly TimeSpan _ttl;

        public ProveedorCredencialRuntimeOracle(Func<DbConnection> admin, TimeSpan ttl)
        {
            _admin = admin;
            _ttl = ttl;
        }

        public CredencialEfimera Obtener(Descriptor descriptor)
        {
            if (!string.Equals(descriptor.Motor, "ORACLE", StringComparison.OrdinalIgnoreCase))
                throw new CredencialRuntimeException("proveedor runtime-owned de Oracle; motor=" + descriptor.Motor);
            string rolBase = descriptor.SecretoRef;
            if (rolBase is null || !RolBase.IsMatch(rolBase))
                throw new CredencialRuntimeException("rol inválido en secretoRef: " + rolBase);
            string rol = rolBase.ToUpperInvariant();
            string usuario = SecretoRuntime.UsuarioMayuscula("GO_RT_", 16);
            char[] clave = SecretoRuntime.Secreto(24);
            DateTimeOffset expira = DateTimeOffset.UtcNow.Add(_ttl);
            string spare4 = VerificadorOracle.Spare4(clave);
            try
            {
                using DbConnection c = _admin();
                c.Open();
                AdminSql.Ejecutar(c, "CREATE USER " + usuario + " IDENTIFIED BY VALUES '" + spare4 + "'");
                try
                {
                    AdminSql.Ejecutar(c, "GRANT CREATE SESSION TO " + usuario);
                    AdminSql.Ejecutar(c, "GRANT " + rol + " TO " + usuario);
                }
                catch
                {
                    try { AdminSql.Ejecutar(c, "DROP USER " + usuario + " CASCADE"); } catch (DbException) { }
                    throw;
                }
                return new CredencialEfimera(usuario, clave, usuario, expira);
            }
            catch (DbException e)
            {
                Array.Clear(clave, 0, clave.Length);
                throw new CredencialRuntimeException("no se pudo provisionar el usuario runtime-owned para " + descriptor.Destino, e);
            }
        }
    }

    /// <summary>Revoca una credencial runtime-owned de Oracle. Paridad con Java.</summary>
    public sealed class RevocadorCredencialRuntimeOracle : IRevocadorCredencial
    {
        private const int YaNoExiste = 1918; // ORA-01918
        private readonly Func<DbConnection> _admin;

        public RevocadorCredencialRuntimeOracle(Func<DbConnection> admin) => _admin = admin;

        public void Revocar(string leaseId)
        {
            if (string.IsNullOrWhiteSpace(leaseId)) return;
            if (!ProveedorCredencialRuntimeOracle.Nombre.IsMatch(leaseId))
                throw new CredencialRuntimeException("nombre de usuario no reconocido, no se borra: " + leaseId);
            try
            {
                using DbConnection c = _admin();
                c.Open();
                try
                {
                    AdminSql.Ejecutar(c, "ALTER USER " + leaseId + " ACCOUNT LOCK");
                }
                catch (DbException e) when (CodigoOra(e) == YaNoExiste)
                {
                    return; // idempotente
                }
                CortarSesiones(c, leaseId);
                try { AdminSql.Ejecutar(c, "DROP USER " + leaseId + " CASCADE"); }
                catch (DbException e) when (CodigoOra(e) == YaNoExiste) { }
            }
            catch (DbException e)
            {
                throw new CredencialRuntimeException("no se pudo revocar el usuario runtime-owned " + leaseId, e);
            }
        }

        private static void CortarSesiones(DbConnection c, string usuario)
        {
            var sesiones = new System.Collections.Generic.List<string>();
            using (DbCommand cmd = c.CreateCommand())
            {
                cmd.CommandText = "SELECT sid, serial# FROM v$session WHERE username = :u";
                DbParameter p = cmd.CreateParameter();
                p.ParameterName = "u";
                p.Value = usuario;
                cmd.Parameters.Add(p);
                using DbDataReader r = cmd.ExecuteReader();
                while (r.Read()) sesiones.Add(r.GetValue(0) + "," + r.GetValue(1));
            }
            foreach (string s in sesiones)
            {
                try { AdminSql.Ejecutar(c, "ALTER SYSTEM KILL SESSION '" + s + "' IMMEDIATE"); }
                catch (DbException) { /* la sesión pudo cerrarse sola */ }
            }
        }

        private static int CodigoOra(DbException e)
        {
            var prop = e.GetType().GetProperty("Number");
            return prop?.GetValue(e) is int n ? n : -1;
        }
    }
}
