package com.jofrantoba.go.adaptador.rotacion;

import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.dto.Fuentes;
import com.jofrantoba.go.contracts.puerto.TerminadorSesiones;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * {@link TerminadorSesiones} por JDBC para PostgreSQL, MySQL, SQL Server y Oracle. Usa una
 * conexión <b>administrativa</b> que aporta operaciones ({@link AbridorAdministrador}), con
 * permiso para bloquear usuarios y terminar sesiones; no pasa por los pools de la aplicación.
 */
public final class TerminadorSesionesJdbc implements TerminadorSesiones {

    @FunctionalInterface
    public interface AbridorAdministrador {
        Connection abrir(Descriptor descriptor) throws SQLException;
    }

    /** El DDL no admite parámetros: el nombre se valida antes de citarlo. */
    private static final Pattern USUARIO = Pattern.compile("[A-Za-z0-9_.$#-]{1,128}");
    private static final long ESPERA_CORTE_NANOS = 5_000_000_000L;

    private final AbridorAdministrador abridor;

    public TerminadorSesionesJdbc(AbridorAdministrador abridor) {
        this.abridor = abridor;
    }

    @Override
    public int terminar(Descriptor d, String usuario) {
        validar(usuario);
        try (Connection c = abridor.abrir(d)) {
            bloquear(c, d.motor(), usuario);
            long fin = System.nanoTime() + ESPERA_CORTE_NANOS;
            int vivas;
            do { // terminar es asíncrono en el motor: se repite hasta verlo en cero
                matar(c, d.motor(), sesiones(c, d.motor(), usuario));
                vivas = sesiones(c, d.motor(), usuario).size();
                if (vivas > 0) {
                    Thread.sleep(50);
                }
            } while (vivas > 0 && System.nanoTime() < fin);
            return vivas;
        } catch (SQLException e) {
            throw new TerminacionException("no se pudieron terminar las sesiones", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TerminacionException("interrumpido al terminar sesiones", e);
        }
    }

    @Override
    public int contar(Descriptor d, String usuario) {
        validar(usuario);
        try (Connection c = abridor.abrir(d)) {
            return sesiones(c, d.motor(), usuario).size();
        } catch (SQLException e) {
            throw new TerminacionException("no se pudieron contar las sesiones", e);
        }
    }

    @Override
    public int contarPosibles(Descriptor d, String usuario) {
        validar(usuario);
        try (Connection c = abridor.abrir(d)) {
            // MySQL y SQL Server, sin permiso para ver sesiones ajenas, no fallan: devuelven cero.
            if (d.motor().equals("MYSQL")) {
                lista(c, "select '1' from information_schema.innodb_trx limit 1", null); // exige PROCESS
            } else if (d.motor().equals("SQLSERVER")
                    && lista(c, "select '1' where has_perms_by_name(null, null, 'VIEW SERVER STATE') = 1", null).isEmpty()) {
                throw new TerminacionException("falta el permiso VIEW SERVER STATE para contar sesiones", null);
            }
            return lista(c, switch (d.motor()) {
                case "POSTGRESQL" -> "with u as (select ?::text as n) select a.pid::text from pg_stat_activity a, u "
                        + "where a.usename = u.n or (a.usename is null and a.usesysid is not null "
                        + "and not exists (select 1 from pg_roles r where r.rolname = u.n))";
                case "MYSQL" -> "select cast(id as char) from information_schema.processlist where user = ?";
                case "SQLSERVER" -> "select cast(session_id as varchar(10)) from sys.dm_exec_sessions "
                        + "where upper(original_login_name) = upper(?)";
                // Entra como app y figura como APP; una sesión KILLED sigue ahí hasta que se limpia.
                case "ORACLE" -> "select sid || ',' || serial# from v$session where upper(username) = upper(?)";
                default -> throw new IllegalArgumentException("motor no soportado: " + d.motor());
            }, usuario).size();
        } catch (SQLException e) {
            throw new TerminacionException("no se pudieron contar las sesiones", e);
        }
    }

    @Override
    public int terminarHuerfanas(Descriptor d) {
        String sql = switch (d.motor()) {
            // Tras DROP ROLE la sesión sigue abierta, con un usesysid que ya no existe.
            case "POSTGRESQL" -> "select pid::text from pg_stat_activity where datname = current_database() "
                    + "and usesysid is not null and usesysid not in (select oid from pg_roles) and application_name = ?";
            case "MYSQL" -> "select cast(p.id as char) from information_schema.processlist p "
                    + "where p.user not in (select user from mysql.user) "
                    + "and p.id in (select processlist_id from performance_schema.session_connect_attrs "
                    + "where attr_name = 'program_name' and attr_value = ?)";
            default -> null; // SQL Server y Oracle no permiten borrar un usuario conectado
        };
        if (sql == null) {
            return 0;
        }
        try (Connection c = abridor.abrir(d)) {
            List<String> ids = lista(c, sql, Fuentes.marcaSesion(d.empresa(), d.fuente(), d.rol()));
            matar(c, d.motor(), ids);
            return ids.size();
        } catch (SQLException e) {
            throw new TerminacionException("no se pudieron terminar las sesiones huérfanas", e);
        }
    }

    private static void bloquear(Connection c, String motor, String u) throws SQLException {
        switch (motor) {
            case "POSTGRESQL" -> {
                if (!lista(c, "select rolname from pg_roles where rolname = ?", u).isEmpty()) {
                    ejecutar(c, "ALTER ROLE \"" + u + "\" NOLOGIN");
                }
            }
            case "MYSQL" -> {
                for (String host : lista(c, "select host from mysql.user where user = ?", u)) {
                    ejecutar(c, "ALTER USER '" + u + "'@'" + host.replace("'", "''") + "' ACCOUNT LOCK");
                }
            }
            case "SQLSERVER" -> {
                if (!lista(c, "select name from sys.sql_logins where name = ?", u).isEmpty()) {
                    ejecutar(c, "ALTER LOGIN [" + u + "] DISABLE");
                }
            }
            case "ORACLE" -> {
                if (!lista(c, "select username from all_users where username = ?", u).isEmpty()) {
                    ejecutar(c, "ALTER USER \"" + u + "\" ACCOUNT LOCK");
                }
            }
            default -> throw new IllegalArgumentException("motor no soportado: " + motor);
        }
    }

    private static List<String> sesiones(Connection c, String motor, String u) throws SQLException {
        return lista(c, switch (motor) {
            case "POSTGRESQL" -> "select pid::text from pg_stat_activity where usename = ?";
            case "MYSQL" -> "select cast(id as char) from information_schema.processlist where user = ?";
            case "SQLSERVER" -> "select cast(session_id as varchar(10)) from sys.dm_exec_sessions "
                    + "where original_login_name = ?";
            case "ORACLE" -> "select sid || ',' || serial# from v$session where username = ? and status <> 'KILLED'";
            default -> throw new IllegalArgumentException("motor no soportado: " + motor);
        }, u);
    }

    private static void matar(Connection c, String motor, List<String> ids) throws SQLException {
        for (String id : ids) {
            try {
                ejecutar(c, switch (motor) {
                    case "POSTGRESQL" -> "select pg_terminate_backend(" + id + ")";
                    case "MYSQL", "SQLSERVER" -> "KILL " + id;
                    case "ORACLE" -> "ALTER SYSTEM KILL SESSION '" + id + "' IMMEDIATE";
                    default -> throw new IllegalArgumentException("motor no soportado: " + motor);
                });
            } catch (SQLException e) {
                if (!yaNoExiste(motor, e.getErrorCode())) {
                    throw e;
                }
            }
        }
    }

    /** La sesión terminó por su cuenta entre la consulta y el corte, o ya está marcada para morir. */
    private static boolean yaNoExiste(String motor, int codigo) {
        return switch (motor) {
            case "MYSQL" -> codigo == 1094;
            case "SQLSERVER" -> codigo == 6106;
            case "ORACLE" -> codigo == 30 || codigo == 31;
            default -> false;
        };
    }

    private static List<String> lista(Connection c, String sql, String parametro) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            if (parametro != null) {
                ps.setString(1, parametro);
            }
            try (ResultSet rs = ps.executeQuery()) {
                List<String> r = new ArrayList<>();
                while (rs.next()) {
                    r.add(rs.getString(1).trim());
                }
                return r;
            }
        }
    }

    private static void ejecutar(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static void validar(String usuario) {
        if (usuario == null || !USUARIO.matcher(usuario).matches()) {
            throw new IllegalArgumentException("nombre de usuario de BD no válido");
        }
    }

    public static final class TerminacionException extends RuntimeException {
        public TerminacionException(String msg, Throwable causa) {
            super(msg, causa);
        }
    }
}
