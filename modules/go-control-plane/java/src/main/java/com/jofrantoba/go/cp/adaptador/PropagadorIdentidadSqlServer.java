package com.jofrantoba.go.cp.adaptador;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.puerto.PropagadorIdentidad;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/**
 * Adaptador Control-Out de {@link PropagadorIdentidad} para <b>SQL Server</b> (INC-04).
 * Propaga la identidad del usuario final a {@code SESSION_CONTEXT} vía
 * {@code sp_set_session_context} — el mecanismo que leen las políticas RLS de SQL Server
 * con {@code SESSION_CONTEXT(N'go_usuario_final')}.
 *
 * <p>Mismo <b>puerto</b> que PostgreSQL/MySQL: el núcleo no cambia; solo cambia este
 * adaptador por motor. La clave es un literal fijo y el <b>valor va parametrizado</b>
 * (sin concatenación); <b>fail-closed</b> ante identidad vacía.
 */
public final class PropagadorIdentidadSqlServer implements PropagadorIdentidad {

    /**
     * {@code sp_reset_connection} no se puede llamar desde un cliente: se deshace a mano lo que se puede. Quedan
     * los bloqueos {@code sp_getapplock} de sesión, otras claves de SESSION_CONTEXT y otras opciones SET.
     */
    private static final String LIMPIAR = "IF @@TRANCOUNT > 0 ROLLBACK; "
            + "REVERT; IF SUSER_SNAME() <> ORIGINAL_LOGIN() THROW 50000, 'la sesion sigue con otra identidad', 1; "
            + "SET TRANSACTION ISOLATION LEVEL READ COMMITTED; SET LOCK_TIMEOUT -1; SET ROWCOUNT 0; SET XACT_ABORT OFF; "
            + "EXEC sp_set_session_context @key = N'go_usuario_final', @value = NULL; "
            + "DECLARE @s nvarchar(max) = N''; SELECT @s += N'DROP TABLE ' + QUOTENAME(n) + N';' FROM ("
            + "SELECT object_id, LEFT(p, LEN(p) - PATINDEX('%[^_]%', REVERSE(p)) + 1) n FROM ("
            + "SELECT object_id, LEFT(name, LEN(name) - 12) p FROM tempdb.sys.tables WHERE name LIKE '#%[_][_]%') a) b "
            + "WHERE OBJECT_ID(N'tempdb..' + QUOTENAME(n)) = object_id; EXEC (@s)";

    @Override
    public Connection aplicar(Connection conexion, Concesion concesion) {
        String usuarioFinal = concesion == null ? null : concesion.usuarioFinal();
        if (usuarioFinal == null || usuarioFinal.isBlank()) {
            throw new IllegalArgumentException("usuarioFinal requerido (fail-closed)");
        }
        try (PreparedStatement ps = conexion.prepareStatement(
                "EXEC sp_set_session_context @key = N'go_usuario_final', @value = ?")) {
            ps.setString(1, usuarioFinal);
            ps.execute();
        } catch (SQLException e) {
            throw new PropagacionIdentidadException("no se pudo propagar la identidad (SQL Server)", e);
        }
        return conexion;
    }

    @Override
    public void revertir(Connection conexion) {
        try {
            LimpiezaSesion.ejecutar(conexion, LIMPIAR);
        } catch (SQLException e) {
            throw new PropagacionIdentidadException("no se pudo limpiar la sesión (SQL Server)", e);
        }
    }

    /** Falla al propagar o revertir la identidad (fail-closed). */
    public static final class PropagacionIdentidadException extends RuntimeException {
        public PropagacionIdentidadException(String msg, Throwable causa) {
            super(msg, causa);
        }
    }
}
