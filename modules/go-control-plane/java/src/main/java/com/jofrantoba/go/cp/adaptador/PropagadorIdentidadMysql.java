package com.jofrantoba.go.cp.adaptador;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.puerto.PropagadorIdentidad;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/**
 * Adaptador Control-Out de {@link PropagadorIdentidad} para <b>MySQL</b> (INC-03). MySQL
 * no tiene RLS nativa ni {@code set_config}; se propaga la identidad del usuario final a
 * una <b>variable de sesión</b> ({@code @go_usuario_final}) que vistas/triggers pueden leer.
 *
 * <p>Mismo <b>puerto</b> que PostgreSQL: el núcleo no cambia; solo cambia este adaptador
 * por motor (diseño agnóstico, ADR-001 / D3). El valor va <b>parametrizado</b> (sin
 * concatenación) y es <b>fail-closed</b> ante identidad vacía.
 */
public final class PropagadorIdentidadMysql implements PropagadorIdentidad {

    @Override
    public Connection aplicar(Connection conexion, Concesion concesion) {
        String usuarioFinal = concesion == null ? null : concesion.usuarioFinal();
        if (usuarioFinal == null || usuarioFinal.isBlank()) {
            throw new IllegalArgumentException("usuarioFinal requerido (fail-closed)");
        }
        try (PreparedStatement ps = conexion.prepareStatement("SET @go_usuario_final = ?")) {
            ps.setString(1, usuarioFinal);
            ps.execute();
        } catch (SQLException e) {
            throw new PropagacionIdentidadException("no se pudo propagar la identidad (MySQL)", e);
        }
        return conexion;
    }

    @Override
    public void revertir(Connection conexion) {
        try {
            if (!LimpiezaSesion.reiniciarMysql(conexion)) {
                LimpiezaSesion.ejecutar(conexion, "ROLLBACK");
                LimpiezaSesion.ejecutar(conexion, "SET @go_usuario_final = NULL");
            }
        } catch (SQLException e) {
            throw new PropagacionIdentidadException("no se pudo limpiar la sesión (MySQL)", e);
        }
    }

    /** Falla al propagar o revertir la identidad (fail-closed). */
    public static final class PropagacionIdentidadException extends RuntimeException {
        public PropagacionIdentidadException(String msg, Throwable causa) {
            super(msg, causa);
        }
    }
}
