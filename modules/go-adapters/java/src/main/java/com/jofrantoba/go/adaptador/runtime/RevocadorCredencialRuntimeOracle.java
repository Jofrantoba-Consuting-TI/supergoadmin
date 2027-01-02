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
 * Revoca una credencial <i>runtime-owned</i> de Oracle por su {@code leaseId} (el nombre del usuario, en mayúscula). Bloquea
 * la cuenta, corta sus sesiones vivas ({@code ALTER SYSTEM KILL SESSION}) y borra el usuario con {@code DROP USER CASCADE}.
 * Idempotente (ORA-01918 = el usuario ya no existe). Solo borra usuarios que casen con el patrón del proveedor.
 */
public final class RevocadorCredencialRuntimeOracle implements RevocadorCredencial {

    /** ORA-01918: user does not exist. */
    private static final int YA_NO_EXISTE = 1918;

    private final DataSource admin;

    public RevocadorCredencialRuntimeOracle(DataSource admin) {
        this.admin = admin;
    }

    @Override
    public void revocar(String leaseId) {
        if (leaseId == null || leaseId.isBlank()) {
            return;
        }
        if (!ProveedorCredencialRuntimeOracle.NOMBRE.matcher(leaseId).matches()) {
            throw new CredencialRuntimeException("nombre de usuario no reconocido, no se borra: " + leaseId);
        }
        try (Connection c = admin.getConnection()) {
            try (Statement s = c.createStatement()) {
                s.executeUpdate("ALTER USER " + leaseId + " ACCOUNT LOCK"); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- DDL con identificador generado por el runtime o validado por patron; el motor no admite parametros en DDL. 1) sin logins nuevos
            } catch (SQLException e) {
                if (e.getErrorCode() == YA_NO_EXISTE) {
                    return; // idempotente
                }
                throw e;
            }
            cortarSesiones(c, leaseId); // 2) cortar las vivas
            try (Statement s = c.createStatement()) {
                s.executeUpdate("DROP USER " + leaseId + " CASCADE"); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- DDL con identificador generado por el runtime o validado por patron; el motor no admite parametros en DDL. 3) borrar
            } catch (SQLException e) {
                if (e.getErrorCode() != YA_NO_EXISTE) {
                    throw e;
                }
            }
        } catch (SQLException e) {
            throw new CredencialRuntimeException("no se pudo revocar el usuario runtime-owned " + leaseId, e);
        }
    }

    private static void cortarSesiones(Connection c, String usuario) throws SQLException {
        List<String> sesiones = new ArrayList<>();
        try (PreparedStatement ps = c.prepareStatement("SELECT sid, serial# FROM v$session WHERE username = ?")) {
            ps.setString(1, usuario);
            try (ResultSet r = ps.executeQuery()) {
                while (r.next()) {
                    sesiones.add(r.getInt(1) + "," + r.getInt(2));
                }
            }
        }
        for (String s : sesiones) {
            try (Statement st = c.createStatement()) {
                st.executeUpdate("ALTER SYSTEM KILL SESSION '" + s + "' IMMEDIATE");
            } catch (SQLException e) {
                // la sesión pudo cerrarse sola entre el SELECT y el KILL: no es un fallo de revocación
            }
        }
    }
}
