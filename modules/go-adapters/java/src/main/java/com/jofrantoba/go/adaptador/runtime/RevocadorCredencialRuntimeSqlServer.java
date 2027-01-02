package com.jofrantoba.go.adaptador.runtime;

import com.jofrantoba.go.contracts.puerto.RevocadorCredencial;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Revoca una credencial <i>runtime-owned</i> de SQL Server por su {@code leaseId} (formato {@code base⟂usuario}, ver
 * {@link ProveedorCredencialRuntimeSqlServer}). Deshabilita el login, corta sus sesiones vivas ({@code KILL}), borra el
 * usuario en su base y luego el login. Todo con {@code IF EXISTS}: idempotente. Solo borra usuarios que casen con el patrón
 * del proveedor: nunca uno ajeno.
 */
public final class RevocadorCredencialRuntimeSqlServer implements RevocadorCredencial {

    private final DataSource admin;

    public RevocadorCredencialRuntimeSqlServer(DataSource admin) {
        this.admin = admin;
    }

    @Override
    public void revocar(String leaseId) {
        if (leaseId == null || leaseId.isBlank()) {
            return;
        }
        int i = leaseId.indexOf(ProveedorCredencialRuntimeSqlServer.SEP);
        if (i < 0) {
            throw new CredencialRuntimeException("leaseId de SQL Server mal formado (falta base): " + leaseId);
        }
        String base = leaseId.substring(0, i);
        String usuario = leaseId.substring(i + 1);
        if (!ProveedorCredencialRuntimeSqlServer.NOMBRE.matcher(usuario).matches()) {
            throw new CredencialRuntimeException("nombre de usuario no reconocido, no se borra: " + usuario);
        }
        try (Connection c = admin.getConnection()) {
            String previa = c.getCatalog();
            c.setCatalog("master");
            try (Statement s = c.createStatement()) {
                // 1) sin logins nuevos
                s.executeUpdate("IF EXISTS (SELECT 1 FROM sys.server_principals WHERE name = N'" + usuario // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- DDL con identificador generado por el runtime o validado por patron; el motor no admite parametros en DDL
                        + "') ALTER LOGIN [" + usuario + "] DISABLE");
                // 2) cortar las sesiones vivas de ese login
                s.executeUpdate("DECLARE @s nvarchar(max) = N''; " // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- DDL con identificador generado por el runtime o validado por patron; el motor no admite parametros en DDL
                        + "SELECT @s = @s + N'KILL ' + CAST(session_id AS nvarchar(10)) + N';' "
                        + "FROM sys.dm_exec_sessions WHERE login_name = N'" + usuario + "'; "
                        + "IF LEN(@s) > 0 EXEC(@s)");
            }
            // 3) borrar el usuario en su base
            try {
                c.setCatalog(base);
                try (Statement s = c.createStatement()) {
                    s.executeUpdate("DROP USER IF EXISTS [" + usuario + "]"); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- DDL con identificador generado por el runtime o validado por patron; el motor no admite parametros en DDL
                }
            } catch (SQLException e) {
                // la base pudo desaparecer; seguimos a borrar el login
            } finally {
                c.setCatalog("master");
            }
            // 4) borrar el login
            try (Statement s = c.createStatement()) {
                s.executeUpdate("IF EXISTS (SELECT 1 FROM sys.server_principals WHERE name = N'" + usuario // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- DDL con identificador generado por el runtime o validado por patron; el motor no admite parametros en DDL
                        + "') DROP LOGIN [" + usuario + "]");
            } finally {
                c.setCatalog(previa);
            }
        } catch (SQLException e) {
            throw new CredencialRuntimeException("no se pudo revocar el login runtime-owned " + usuario, e);
        }
    }
}
