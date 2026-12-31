package com.jofrantoba.go.gobierno.proceso;

import com.jofrantoba.go.adaptador.rotacion.TerminadorSesionesJdbc;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.gobierno.repositorio.Bd;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Encuentra y retira las cuentas de BD que no emite OpenBao: con ellas una aplicación entra sin pasar por GO. Retirar es
 * bloquear y cortar, no borrar: la cuenta conserva sus objetos y permisos, y se puede reactivar.
 *
 * <p>Se usa por consola y con una cuenta de administración de la base. Nunca retira nada por su cuenta.
 */
public final class ProcesoCuentas {

    public enum Origen {
        /** Fuera de GO: es lo que hay que retirar. */
        ANTIGUA,
        /** La emitió OpenBao, según su nombre ({@code v-…}). */
        OPENBAO,
        /** La del motor, la que ejecuta esta orden o una que se pidió conservar. */
        ADMINISTRACION
    }

    /** @param programas lo que cada sesión abierta ahora dice ser; {@code go-…} es un pool de GO */
    public record Cuenta(String nombre, Origen origen, boolean activa, int sesiones, Set<String> programas) {
    }

    private static final String RETIRO = "ACCOUNT_DISABLE";

    private final Bd bd;
    private final Descriptor destino;
    private final String url;
    private final String usuario;
    private final String clave;
    private final Set<String> conservar;

    /** @param conservar cuentas que no deben retirarse: la que usa OpenBao, réplicas, respaldos, vigilancia */
    public ProcesoCuentas(Bd bd, String url, String usuario, String clave, Set<String> conservar) {
        this.bd = bd;
        this.url = url;
        this.usuario = usuario;
        this.clave = clave;
        this.conservar = conservar.stream().map(ProcesoCuentas::comparable).collect(Collectors.toSet());
        String motor = switch (url.split(":")[1]) {
            case "postgresql" -> "POSTGRESQL";
            case "mysql" -> "MYSQL";
            case "sqlserver" -> "SQLSERVER";
            case "oracle" -> "ORACLE";
            default -> throw new IllegalArgumentException("motor no soportado: " + url.split(":")[1]);
        };
        this.destino = new Descriptor("cuentas", "-", "-", motor, "-", 0, "-", "-", "-");
    }

    public List<Cuenta> listar() {
        return listar(true);
    }

    private List<Cuenta> listar(boolean exigirVista) {
        try (Connection c = abrir()) {
            if (exigirVista) {
                exigirVerSesiones(c);
            }
            List<Cuenta> l = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(consulta()); var r = ps.executeQuery()) {
                while (r.next()) {
                    String n = r.getString(1).strip();
                    String programa = r.getString(3);
                    boolean conSesion = r.getInt(4) == 1;
                    Set<String> programas = new TreeSet<>(conSesion ? List.of(programa == null || programa.isBlank() ? "?" : programa.strip()) : List.of());
                    if (!l.isEmpty() && l.getLast().nombre.equals(n)) { // una fila por sesión
                        Cuenta x = l.removeLast();
                        programas.addAll(x.programas);
                        l.add(new Cuenta(n, x.origen, x.activa || r.getInt(2) == 1, x.sesiones + 1, programas));
                    } else {
                        l.add(new Cuenta(n, origen(n), r.getInt(2) == 1, conSesion ? 1 : 0, programas));
                    }
                }
            }
            return l;
        } catch (SQLException e) {
            throw new IllegalStateException("no se pudieron leer las cuentas de la base", e);
        }
    }

    /** Impide que la cuenta entre y corta lo que tenga abierto. */
    public void retirar(String operador, String nombre, String motivo) {
        Cuenta c = exigir(nombre, motivo);
        if (c.origen != Origen.ANTIGUA) {
            throw new IllegalArgumentException("'" + nombre + "' no se retira: es de " + c.origen.name().toLowerCase(java.util.Locale.ROOT));
        }
        auditar(operador, RETIRO, nombre, "started", motivo); // antes de tocar nada: si no se puede anotar, no se hace
        int quedan = new TerminadorSesionesJdbc(d -> abrir()).terminar(destino, nombre);
        auditar(operador, RETIRO, nombre, quedan == 0 ? "ok" : "partial", quedan + " sesiones abiertas");
        if (quedan > 0) {
            throw new IllegalStateException("'" + nombre + "' quedó bloqueada, pero siguen abiertas " + quedan + " sesiones");
        }
    }

    /** Deshace {@link #retirar}. */
    public void reactivar(String operador, String nombre, String motivo) {
        if (motivo == null || motivo.isBlank() || nombre == null || !nombre.matches("[A-Za-z0-9_.$#-]{1,128}")) {
            throw new IllegalArgumentException("faltan la cuenta y el motivo");
        }
        auditar(operador, "ACCOUNT_ENABLE", nombre, "started", motivo);
        try (Connection c = abrir(); var s = c.createStatement()) {
            switch (destino.motor()) {
                case "POSTGRESQL" -> s.execute("ALTER ROLE \"" + nombre + "\" LOGIN");
                case "SQLSERVER" -> s.execute("ALTER LOGIN [" + nombre + "] ENABLE");
                case "ORACLE" -> s.execute("ALTER USER \"" + nombre + "\" ACCOUNT UNLOCK");
                default -> {
                    List<String> equipos = new ArrayList<>();
                    try (PreparedStatement ps = c.prepareStatement("select host from mysql.user where user = ?")) {
                        ps.setString(1, nombre);
                        try (var r = ps.executeQuery()) {
                            while (r.next()) {
                                equipos.add(r.getString(1));
                            }
                        }
                    }
                    for (String h : equipos) {
                        s.execute("ALTER USER '" + nombre + "'@'" + h.replace("'", "''") + "' ACCOUNT UNLOCK");
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("no se pudo reactivar la cuenta", e);
        }
        auditar(operador, "ACCOUNT_ENABLE", nombre, "ok", motivo);
    }

    private Cuenta exigir(String nombre, String motivo) {
        if (motivo == null || motivo.isBlank()) {
            throw new IllegalArgumentException("falta el motivo");
        }
        return listar(true).stream().filter(c -> c.nombre.equals(nombre)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no existe la cuenta '" + nombre + "', o ya no puede entrar"));
    }

    private Origen origen(String n) {
        String x = comparable(n);
        if (x.equals(comparable(usuario)) || conservar.contains(x) || Set.of("postgres", "root", "sa", "sys", "system").contains(x)) {
            return Origen.ADMINISTRACION;
        }
        return x.matches("v[-_].+") ? Origen.OPENBAO : Origen.ANTIGUA;
    }

    /** Una fila por sesión (o una sin sesión): cuenta, puede entrar, programa, hay sesión. Ordenadas por cuenta. */
    private String consulta() {
        return switch (destino.motor()) {
            // Un rol sin LOGIN suele ser un grupo: no se lista.
            case "POSTGRESQL" -> "select r.rolname, 1, a.application_name, case when a.pid is null then 0 else 1 end from pg_roles r"
                    + " left join pg_stat_activity a on a.usesysid = r.oid and a.backend_type = 'client backend' and a.pid <> pg_backend_pid()"
                    + " where r.rolcanlogin order by 1";
            case "MYSQL" -> "select u.user, case when u.account_locked = 'N' then 1 else 0 end, t.attr_value, case when p.id is null then 0 else 1 end"
                    + " from (select user, min(account_locked) as account_locked from mysql.user group by user) u"
                    + " left join information_schema.processlist p on p.user = u.user and p.id <> connection_id()"
                    + " left join performance_schema.session_connect_attrs t on t.processlist_id = p.id and t.attr_name = 'program_name'"
                    + " where u.user not in ('mysql.sys', 'mysql.session', 'mysql.infoschema') order by 1";
            case "SQLSERVER" -> "select l.name, 1 - l.is_disabled, s.program_name, case when s.session_id is null then 0 else 1 end"
                    + " from sys.server_principals l left join sys.dm_exec_sessions s on s.original_login_name = l.name and s.session_id <> @@spid"
                    + " where l.type = 'S' and l.name not like '##%' order by 1"; // solo las de clave: las de Windows no llevan clave en la aplicación
            default -> "select u.username, case when u.account_status like '%LOCKED%' then 0 else 1 end, s.program, case when s.sid is null then 0 else 1 end"
                    + " from dba_users u left join v$session s on s.username = u.username and s.audsid <> sys_context('userenv', 'sessionid')"
                    + " where u.oracle_maintained = 'N' or u.username in ('SYS', 'SYSTEM') order by 1";
        };
    }

    /** MySQL y SQL Server, sin permiso para ver sesiones ajenas, no fallan: dirían que nadie usa la cuenta. */
    private void exigirVerSesiones(Connection c) throws SQLException {
        String sql = switch (destino.motor()) {
            case "POSTGRESQL" -> "select case when pg_has_role('pg_read_all_stats', 'usage') then 1 else 0 end";
            case "SQLSERVER" -> "select has_perms_by_name(null, null, 'VIEW SERVER STATE')";
            case "MYSQL" -> "select count(*) from (select 1 from information_schema.innodb_trx limit 1) t"; // exige PROCESS
            default -> "select 1 from dual"; // v$session y dba_users ya fallan sin permiso
        };
        try (var s = c.createStatement(); var r = s.executeQuery(sql)) {
            if (r.next() && r.getInt(1) == 0 && !destino.motor().equals("MYSQL")) {
                throw new IllegalStateException("la cuenta de administración no puede ver las sesiones de las demás");
            }
        }
    }

    private Connection abrir() throws SQLException {
        return DriverManager.getConnection(url, usuario, clave);
    }

    private String recurso(String nombre) {
        return url.split("[?;]")[0] + " " + nombre;
    }

    private void auditar(String operador, String accion, String nombre, String resultado, String detalle) {
        bd.enTx(tx -> {
            tx.auditar(operador, accion, recurso(nombre), resultado, detalle);
            return null;
        });
    }

    private static String comparable(String n) {
        return n.toLowerCase(java.util.Locale.ROOT);
    }
}
