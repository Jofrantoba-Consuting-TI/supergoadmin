package com.jofrantoba.go.cp.adaptador;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.puerto.PropagadorIdentidad;

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.SQLException;

/**
 * Adaptador Control-Out de {@link PropagadorIdentidad} para <b>Oracle</b> (ADR-014, opción c:
 * integración nativa gobernada). Propaga la identidad del usuario final al
 * <b>client identifier</b> de la sesión vía {@code DBMS_SESSION.SET_IDENTIFIER} — el mecanismo
 * que leen las políticas <b>VPD / Real Application Security</b> y el <b>Unified Auditing</b> de
 * Oracle con {@code SYS_CONTEXT('USERENV','CLIENT_IDENTIFIER')}.
 *
 * <p>Mismo <b>puerto</b> que PostgreSQL/MySQL/SQL Server: el núcleo no cambia; solo cambia este
 * adaptador por motor. El valor va <b>parametrizado</b> (bind, sin concatenación de SQL) y es
 * <b>fail-closed</b> ante identidad vacía. La identidad se <b>revierte</b> al devolver la conexión
 * al pool ({@code DBMS_SESSION.CLEAR_IDENTIFIER}), regla {@code GO-10}.
 *
 * <p>La autenticación por usuario real (proxy auth, {@code GRANT CONNECT THROUGH}) y las
 * credenciales dinámicas (motor Oracle de OpenBao) son responsabilidad del plano de control y del
 * proveedor de credenciales; aquí solo se propaga la identidad sobre la conexión ya abierta.
 */
public final class PropagadorIdentidadOracle implements PropagadorIdentidad {

    /** Quedan los roles activados con SET ROLE, CURRENT_SCHEMA y las filas de tablas temporales de sesión. */
    private static final String LIMPIAR = "BEGIN ROLLBACK; DBMS_SESSION.CLEAR_IDENTIFIER(); "
            + "EXECUTE IMMEDIATE 'ALTER SESSION SET ISOLATION_LEVEL = READ COMMITTED'; "
            + "DBMS_SESSION.MODIFY_PACKAGE_STATE(DBMS_SESSION.REINITIALIZE); END;";

    @Override
    public Connection aplicar(Connection conexion, Concesion concesion) {
        String usuarioFinal = concesion == null ? null : concesion.usuarioFinal();
        if (usuarioFinal == null || usuarioFinal.isBlank()) {
            throw new IllegalArgumentException("usuarioFinal requerido (fail-closed)");
        }
        try (CallableStatement cs = conexion.prepareCall("BEGIN DBMS_SESSION.SET_IDENTIFIER(?); END;")) {
            cs.setString(1, usuarioFinal);
            cs.execute();
        } catch (SQLException e) {
            throw new PropagacionIdentidadException("no se pudo propagar la identidad (Oracle)", e);
        }
        return conexion;
    }

    @Override
    public void revertir(Connection conexion) {
        try {
            LimpiezaSesion.ejecutar(conexion, LIMPIAR);
        } catch (SQLException e) {
            throw new PropagacionIdentidadException("no se pudo limpiar la sesión (Oracle)", e);
        }
    }

    /** Falla al propagar o revertir la identidad (fail-closed). */
    public static final class PropagacionIdentidadException extends RuntimeException {
        public PropagacionIdentidadException(String msg, Throwable causa) {
            super(msg, causa);
        }
    }
}
