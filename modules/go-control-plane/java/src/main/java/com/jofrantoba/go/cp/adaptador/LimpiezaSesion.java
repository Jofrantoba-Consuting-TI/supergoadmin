package com.jofrantoba.go.cp.adaptador;

import java.lang.reflect.InvocationTargetException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/** Lo común al limpiar una sesión antes de que la use otra persona. */
final class LimpiezaSesion {

    private LimpiezaSesion() {
    }

    /** Ejecuta un lote y recorre todos sus resultados: un error en el medio solo aparece al llegar a él. */
    static void ejecutar(Connection conexion, String lote) throws SQLException {
        try (Statement s = conexion.createStatement()) {
            boolean filas = s.execute(lote);
            while (filas || s.getUpdateCount() != -1) {
                filas = s.getMoreResults();
            }
        }
    }

    /**
     * Pide a MySQL que reinicie la sesión (COM_RESET_CONNECTION). No existe en SQL, solo en el driver oficial, que
     * este módulo no exige.
     *
     * @return {@code false} si la conexión es de otro driver
     */
    static boolean reiniciarMysql(Connection conexion) throws SQLException {
        try {
            Class<?> oficial = Class.forName("com.mysql.cj.jdbc.JdbcConnection");
            if (!conexion.isWrapperFor(oficial)) {
                return false;
            }
            oficial.getMethod("resetServerState").invoke(conexion.unwrap(oficial));
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        } catch (InvocationTargetException e) {
            throw e.getCause() instanceof SQLException s ? s : new SQLException(e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new SQLException(e);
        }
    }
}
