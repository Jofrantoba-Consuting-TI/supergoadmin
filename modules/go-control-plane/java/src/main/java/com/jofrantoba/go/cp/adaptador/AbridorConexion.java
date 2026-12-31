package com.jofrantoba.go.cp.adaptador;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Abre una conexion JDBC con las credenciales dadas. En produccion lo respalda un
 * pool (HikariCP) por (empresa, rol, version); en pruebas, un doble.
 * Aislar esto permite probar Control-Out sin una BD real.
 */
@FunctionalInterface
public interface AbridorConexion {
    Connection abrir(String jdbcUrl, String usuario, char[] secreto) throws SQLException;
}
