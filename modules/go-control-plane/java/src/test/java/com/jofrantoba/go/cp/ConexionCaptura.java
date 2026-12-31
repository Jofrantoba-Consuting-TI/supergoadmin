package com.jofrantoba.go.cp;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Doble de {@link Connection} (proxy JDBC) para pruebas sin BD: captura el SQL
 * preparado, los parametros enlazados y las ejecuciones. Permite asertar que la
 * propagacion/auditoria usa consultas <b>parametrizadas</b>, no concatenadas.
 */
public final class ConexionCaptura {

    public final List<String> sqlsPreparados = new ArrayList<>();
    public final List<String> ejecutados = new ArrayList<>();
    public final Map<Integer, String> parametros = new LinkedHashMap<>();
    public boolean cerrada = false;

    public Connection conexion() {
        return (Connection) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class[]{Connection.class}, (p, m, a) -> {
                    switch (m.getName()) {
                        case "prepareStatement":
                            String sql = (String) a[0];
                            sqlsPreparados.add(sql);
                            return preparado(sql, PreparedStatement.class);
                        case "prepareCall":
                            String call = (String) a[0];
                            sqlsPreparados.add(call);
                            return preparado(call, CallableStatement.class);
                        case "createStatement":
                            return preparado(null, PreparedStatement.class);
                        case "close":
                            cerrada = true;
                            return null;
                        case "isClosed":
                            return cerrada;
                        case "toString":
                            return "ConexionCaptura";
                        default:
                            return defecto(m);
                    }
                });
    }

    private Object preparado(String sqlPreparado, Class<?> iface) {
        return Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{iface}, (p, m, a) -> {
                    switch (m.getName()) {
                        case "setString":
                            parametros.put((Integer) a[0], (String) a[1]);
                            return null;
                        case "setNull":
                            parametros.put((Integer) a[0], null);
                            return null;
                        case "execute":
                        case "executeUpdate":
                        case "executeQuery":
                            String s = (a != null && a.length > 0 && a[0] instanceof String)
                                    ? (String) a[0] : sqlPreparado;
                            if (s != null) {
                                ejecutados.add(s);
                            }
                            return defecto(m);
                        case "getUpdateCount":
                            return -1; // no hay más resultados
                        case "close":
                            return null;
                        case "toString":
                            return "PS:" + sqlPreparado;
                        default:
                            return defecto(m);
                    }
                });
    }

    private static Object defecto(Method m) {
        Class<?> rt = m.getReturnType();
        if (rt == boolean.class) {
            return Boolean.FALSE;
        }
        if (rt == int.class) {
            return 0;
        }
        if (rt == long.class) {
            return 0L;
        }
        return null;
    }
}
