package com.jofrantoba.go.adaptador.runtime;

import com.jofrantoba.go.contracts.puerto.RevocadorCredencial;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Revoca una credencial <i>runtime-owned</i> de MySQL por su {@code leaseId} (el nombre del usuario). Le bloquea la cuenta,
 * corta sus conexiones vivas ({@code KILL}) y borra el usuario. Idempotente. Solo borra usuarios que casen con el patrón de
 * {@link ProveedorCredencialRuntimeMysql}: nunca un usuario ajeno.
 */
public final class RevocadorCredencialRuntimeMysql implements RevocadorCredencial {

    /** ER_CANNOT_USER: el usuario ya no existe. */
    private static final int YA_NO_EXISTE = 1396;

    private final DataSource admin;

    public RevocadorCredencialRuntimeMysql(DataSource admin) {
        this.admin = admin;
    }

    @Override
    public void revocar(String leaseId) {
        if (leaseId == null || leaseId.isBlank()) {
            return;
        }
        if (!ProveedorCredencialRuntimeMysql.NOMBRE.matcher(leaseId).matches()) {
            throw new CredencialRuntimeException("nombre de usuario no reconocido, no se borra: " + leaseId);
        }
        try (Connection c = admin.getConnection()) {
            try (Statement s = c.createStatement()) {
                s.executeUpdate("ALTER USER '" + leaseId + "'@'%' ACCOUNT LOCK"); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- DDL con identificador generado por el runtime o validado por patron; el motor no admite parametros en DDL. 1) sin logins nuevos
            } catch (SQLException e) {
                if (e.getErrorCode() == YA_NO_EXISTE) {
                    return; // idempotente
                }
                throw e;
            }
            cortarSesiones(c, leaseId); // 2) cortar las vivas
            try (Statement s = c.createStatement()) {
                s.executeUpdate("DROP USER IF EXISTS '" + leaseId + "'@'%'"); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- DDL con identificador generado por el runtime o validado por patron; el motor no admite parametros en DDL. 3) borrar
            }
        } catch (SQLException e) {
            throw new CredencialRuntimeException("no se pudo revocar el usuario runtime-owned " + leaseId, e);
        }
    }

    private static void cortarSesiones(Connection c, String usuario) throws SQLException {
        List<Long> ids = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT id FROM information_schema.processlist WHERE user = ?")) {
            ps.setString(1, usuario);
            try (ResultSet r = ps.executeQuery()) {
                while (r.next()) {
                    ids.add(r.getLong(1));
                }
            }
        }
        for (long id : ids) {
            try (Statement s = c.createStatement()) {
                s.executeUpdate("KILL CONNECTION " + id);
            } catch (SQLException e) {
                // la sesión pudo cerrarse sola entre el SELECT y el KILL: no es un fallo de revocación
            }
        }
    }
}
