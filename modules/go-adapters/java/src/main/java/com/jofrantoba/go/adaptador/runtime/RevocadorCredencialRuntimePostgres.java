package com.jofrantoba.go.adaptador.runtime;

import com.jofrantoba.go.contracts.puerto.RevocadorCredencial;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Revoca una credencial <i>runtime-owned</i> de PostgreSQL por su {@code leaseId}, que es el <b>nombre del rol</b> que el
 * runtime creó. Le quita el login, corta sus sesiones vivas y borra el rol. Idempotente (usa {@code IF EXISTS}).
 *
 * <p>Solo borra roles que casen con el patrón de {@link ProveedorCredencialRuntimePostgres} ({@code go_rt_*}): nunca un
 * rol ajeno, aunque llegue un {@code leaseId} inesperado.
 */
public final class RevocadorCredencialRuntimePostgres implements RevocadorCredencial {

    private final DataSource admin;

    public RevocadorCredencialRuntimePostgres(DataSource admin) {
        this.admin = admin;
    }

    @Override
    public void revocar(String leaseId) {
        if (leaseId == null || leaseId.isBlank()) {
            return;
        }
        if (!ProveedorCredencialRuntimePostgres.NOMBRE.matcher(leaseId).matches()) {
            throw new CredencialRuntimeException("nombre de rol no reconocido, no se borra: " + leaseId);
        }
        try (Connection c = admin.getConnection()) {
            try (Statement s = c.createStatement()) {
                // 1) sin login: no entran sesiones nuevas mientras cerramos las vivas.
                s.executeUpdate("ALTER ROLE \"" + leaseId + "\" NOLOGIN"); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- DDL con identificador generado por el runtime o validado por patron; el motor no admite parametros en DDL
            } catch (SQLException e) {
                if (!yaNoExiste(e)) {
                    throw e;
                }
                return; // ya se había borrado: idempotente
            }
            try (PreparedStatement ps = c.prepareStatement("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = ?")) {
                ps.setString(1, leaseId); // 2) cortar las sesiones vivas de ese rol
                ps.execute();
            }
            try (Statement s = c.createStatement()) {
                s.executeUpdate("DROP ROLE IF EXISTS \"" + leaseId + "\""); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- DDL con identificador generado por el runtime o validado por patron; el motor no admite parametros en DDL. 3) el lugar se libera cuando el usuario ya no existe
            }
        } catch (SQLException e) {
            throw new CredencialRuntimeException("no se pudo revocar el rol runtime-owned " + leaseId, e);
        }
    }

    /** 42704 = undefined_object: el rol ya no está. */
    private static boolean yaNoExiste(SQLException e) {
        return "42704".equals(e.getSQLState());
    }
}
