package com.jofrantoba.go.cp.adaptador;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.puerto.PropagadorIdentidad;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/**
 * Adaptador Control-Out de {@link PropagadorIdentidad} para PostgreSQL. Propaga la
 * identidad del usuario final a un GUC de sesion ({@code go.usuario_final}) que las
 * politicas RLS leen con {@code current_setting('go.usuario_final')}.
 *
 * <p><b>Seguridad</b>: el nombre del parametro y el valor van <b>parametrizados</b>
 * ({@code set_config(?, ?, false)}) — no hay concatenacion, asi que un usuarioFinal
 * malicioso es un dato, nunca SQL. {@link #revertir} deja la sesion como al abrirla para
 * que una conexion del pool no herede nada al siguiente prestamo.
 */
public final class PropagadorIdentidadPostgres implements PropagadorIdentidad {

    /** DISCARD ALL, salvo que conserva las sentencias preparadas del driver. */
    private static final String LIMPIAR = "RESET SESSION AUTHORIZATION; RESET ALL; CLOSE ALL; UNLISTEN *; "
            + "SELECT pg_advisory_unlock_all(); DISCARD TEMP; DISCARD SEQUENCES";

    private static final String GUC = "go.usuario_final";

    @Override
    public Connection aplicar(Connection conexion, Concesion concesion) {
        String usuarioFinal = concesion == null ? null : concesion.usuarioFinal();
        if (usuarioFinal == null || usuarioFinal.isBlank()) {
            throw new IllegalArgumentException("usuarioFinal requerido (fail-closed)");
        }
        try (PreparedStatement ps = conexion.prepareStatement("select set_config(?, ?, false)")) {
            ps.setString(1, GUC);
            ps.setString(2, usuarioFinal);
            ps.execute();
        } catch (SQLException e) {
            throw new PropagacionIdentidadException("no se pudo propagar la identidad", e);
        }
        return conexion;
    }

    @Override
    public void revertir(Connection conexion) {
        try {
            // El driver solo manda ROLLBACK si el servidor dice que hay una transacción, también si se abrió con texto.
            conexion.setAutoCommit(false);
            conexion.rollback();
            conexion.setAutoCommit(true);
            LimpiezaSesion.ejecutar(conexion, LIMPIAR);
        } catch (SQLException e) {
            throw new PropagacionIdentidadException("no se pudo limpiar la sesión", e);
        }
    }

    /** Falla al propagar o revertir la identidad (fail-closed). */
    public static final class PropagacionIdentidadException extends RuntimeException {
        public PropagacionIdentidadException(String msg, Throwable causa) {
            super(msg, causa);
        }
    }
}
