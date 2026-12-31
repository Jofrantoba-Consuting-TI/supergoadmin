package com.jofrantoba.go.gobierno.proceso;

import com.jofrantoba.go.gobierno.repositorio.Bd;
import com.jofrantoba.go.gobierno.repositorio.Bd.Tx;
import com.jofrantoba.go.gobierno.proceso.Definicion.Campo;
import com.jofrantoba.go.gobierno.proceso.Definicion.Tabla;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import static com.jofrantoba.go.gobierno.proceso.DocumentoYaml.documento;
import static com.jofrantoba.go.gobierno.proceso.DocumentoYaml.instante;
import static com.jofrantoba.go.gobierno.proceso.DocumentoYaml.logico;
import static com.jofrantoba.go.gobierno.proceso.DocumentoYaml.mapa;
import static com.jofrantoba.go.gobierno.proceso.DocumentoYaml.soloCampos;
import static com.jofrantoba.go.gobierno.proceso.DocumentoYaml.texto;

/**
 * Importa y exporta todo el gobierno en YAML.
 *
 * <ul>
 *   <li><b>Importar</b> aplica {@code spec} e ignora {@code status}: <b>un YAML no puede aprobarse a sí mismo</b>. Las
 *       políticas entran como borrador y las concesiones como solicitud. Se aplica entero o nada, y repetirlo no cambia nada.
 *       Lo que no está en el archivo no se toca.</li>
 *   <li><b>Restaurar</b> aplica también {@code status}. Solo en una base vacía y desde la máquina del servicio.</li>
 * </ul>
 */
public final class ProcesoDefiniciones {

    private static final Set<String> GRANT = Set.of("name", "application", "workload", "environment", "tenant", "databaseService",
            "accessProfile", "accessMode", "justification", "validFrom", "expiresAt");

    private final Bd bd;

    public ProcesoDefiniciones(Bd bd) {
        this.bd = bd;
    }

    /** Un renglón por documento que cambia algo. */
    public record Cambio(int documento, String kind, String nombre, String efecto) {
    }

    public List<Cambio> importar(Actor actor, String yaml, boolean simular) {
        actor.exigirRol(Actor.ADMIN);
        actor.exigirTodas();
        List<DocumentoYaml> docs = DocumentoYaml.leer(yaml);
        return bd.enTx(tx -> {
            List<Cambio> c = aplicar(tx, docs, actor.usuario(), false);
            tx.auditar(actor.usuario(), "IMPORT", docs.size() + " documentos", "ok", resumen(c));
            return c;
        }, !simular);
    }

    /** Reconstruye una instalación desde su exportación, con aprobaciones e historial. */
    public List<Cambio> restaurar(String operador, String yaml) {
        List<DocumentoYaml> docs = DocumentoYaml.leer(yaml);
        return bd.enTx(tx -> {
            if (tx.uno("SELECT EXISTS (SELECT FROM go_registry.organization) OR EXISTS (SELECT FROM go_registry.environment)"
                    + " OR EXISTS (SELECT FROM go_empresa)", r -> r.getBoolean(1)).orElseThrow()) {
                throw new IllegalArgumentException("solo se restaura en una base vacía");
            }
            List<Cambio> c = aplicar(tx, docs, operador, true);
            tx.auditar(operador, "RESTORE", docs.size() + " documentos", "ok", resumen(c));
            return c;
        });
    }

    private static String resumen(List<Cambio> c) {
        String s = String.join("; ", c.stream().map(x -> x.efecto() + " " + x.kind() + " " + x.nombre()).toList());
        return s.length() > 20_000 ? s.substring(0, 20_000) + "…" : s;
    }

    private static List<Cambio> aplicar(Tx tx, List<DocumentoYaml> docs, String actor, boolean restaurar) throws SQLException {
        tx.lista("SELECT pg_advisory_xact_lock(hashtext('go_gobierno.import'))", r -> 0);
        for (DocumentoYaml d : docs) {
            if (!Definicion.ORDEN.contains(d.kind)) {
                throw new IllegalArgumentException("documento " + d.numero + ": kind desconocido '" + d.kind + "'");
            }
        }
        List<Cambio> cambios = new ArrayList<>();
        Set<String> vistos = new HashSet<>();
        for (String kind : Definicion.ORDEN) { // el orden del archivo no importa
            for (DocumentoYaml d : docs) {
                if (!d.kind.equals(kind)) {
                    continue;
                }
                try {
                    Resultado r = switch (kind) {
                        case "Workload" -> componente(tx, d, actor, restaurar);
                        case "RolePolicy" -> politica(tx, d, actor, restaurar);
                        case "ServiceGrant" -> concesion(tx, d, actor, restaurar);
                        default -> simple(tx, Definicion.POR_KIND.get(kind), d.spec);
                    };
                    if (!vistos.add(kind + " " + r.nombre)) {
                        throw new IllegalArgumentException("'" + r.nombre + "' está dos veces en el archivo");
                    }
                    if (r.efecto != null) {
                        cambios.add(new Cambio(d.numero, kind, r.nombre, r.efecto));
                    }
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("documento " + d.numero + " (" + kind + "): " + e.getMessage(), e);
                } catch (SQLException e) {
                    RuntimeException t = Bd.traducir(e);
                    throw t instanceof IllegalArgumentException
                            ? new IllegalArgumentException("documento " + d.numero + " (" + kind + "): " + t.getMessage(), e) : t;
                }
            }
        }
        return cambios;
    }

    /** @param efecto {@code null} = ya estaba igual */
    private record Resultado(String nombre, String efecto) {
    }

    private static Resultado simple(Tx tx, Definicion def, Map<String, Object> spec) throws SQLException {
        soloCampos(spec, new HashSet<>(def.campos().stream().map(Campo::yaml).toList()), "spec");
        String efecto = null;
        List<String> nombre = new ArrayList<>();
        for (Tabla t : def.tablas()) {
            Object[] args = t.campos().stream().map(c -> leer(spec, c)).toArray();
            Optional<Boolean> nueva = tx.uno(t.insertar(), r -> r.getBoolean(1), args);
            if (nueva.isPresent()) {
                efecto = nueva.get() && !"cambia".equals(efecto) ? "crea" : "cambia";
            }
            if (nombre.isEmpty()) {
                for (int i = 0; i < args.length; i++) {
                    if (t.campos().get(i).clave()) {
                        nombre.add(String.valueOf(args[i]));
                    }
                }
            }
        }
        return new Resultado(String.join("/", nombre), efecto);
    }

    private static Object leer(Map<String, Object> spec, Campo c) {
        return switch (c.tipo()) {
            case TEXTO -> texto(spec, c.yaml(), (String) c.porDefecto());
            case ENTERO -> DocumentoYaml.entero(spec, c.yaml(), c.porDefecto());
            case LOGICO -> logico(spec, c.yaml(), c.porDefecto());
        };
    }

    /** Las identidades que falten en la lista se desactivan; sin el campo {@code identities} no se tocan. */
    private static Resultado componente(Tx tx, DocumentoYaml d, String actor, boolean restaurar) throws SQLException {
        Map<String, Object> propio = new LinkedHashMap<>(d.spec);
        Object ids = propio.remove("identities");
        Resultado r = simple(tx, Definicion.POR_KIND.get("Workload"), propio);
        if (ids == null) {
            return r;
        }
        String app = texto(d.spec, "application", null);
        String wl = texto(d.spec, "workload", null);
        String efecto = r.efecto;
        Map<String, Map<String, Object>> registro = new LinkedHashMap<>();
        if (restaurar) {
            for (Object o : DocumentoYaml.lista(d.status, "identities")) {
                Map<String, Object> m = mapa(o, "status.identities");
                registro.put(texto(m, "spiffeId", null), m);
            }
        }
        List<String> dadas = new ArrayList<>();
        for (Object o : DocumentoYaml.lista(d.spec, "identities")) {
            Map<String, Object> m = mapa(o, "identities");
            soloCampos(m, Set.of("environment", "spiffeId", "active"), "identities");
            String id = texto(m, "spiffeId", null);
            dadas.add(id);
            String por = restaurar ? texto(registro.getOrDefault(id, Map.of()), "registeredBy", null) : actor;
            Instant en = restaurar ? instante(registro.get(id), "registeredAt", null) : null;
            // Moverla a otro componente o entorno lo rechaza la base; reactivarla cuenta como registrarla de nuevo.
            int n = tx.ejecutar("""
                    INSERT INTO go_registry.workload_identity AS t
                           (spiffe_id, application, workload, environment, active, registered_by, registered_at)
                    VALUES (?, ?, ?, ?, ?, ?, coalesce(?::timestamptz, clock_timestamp()))
                    ON CONFLICT (spiffe_id) DO UPDATE SET application = EXCLUDED.application, workload = EXCLUDED.workload,
                           environment = EXCLUDED.environment, active = EXCLUDED.active,
                           registered_by = CASE WHEN EXCLUDED.active AND NOT t.active THEN EXCLUDED.registered_by ELSE t.registered_by END
                     WHERE (t.application, t.workload, t.environment, t.active) IS DISTINCT FROM
                           (EXCLUDED.application, EXCLUDED.workload, EXCLUDED.environment, EXCLUDED.active)""",
                    id, app, wl, texto(m, "environment", null), logico(m, "active", true), por, en);
            efecto = n > 0 && efecto == null ? "cambia" : efecto;
        }
        int fuera = tx.ejecutar("UPDATE go_registry.workload_identity SET active = false"
                + " WHERE application = ? AND workload = ? AND active AND NOT spiffe_id = ANY (?)", app, wl, dadas.toArray(String[]::new));
        return new Resultado(r.nombre, fuera > 0 && efecto == null ? "cambia" : efecto);
    }

    private static String[] operaciones(Map<String, Object> m) {
        TreeSet<String> ops = new TreeSet<>();
        for (Object o : DocumentoYaml.lista(m, "operations")) {
            if (!(o instanceof String s) || s.isBlank()) {
                throw new IllegalArgumentException("'operations' debe ser una lista de nombres");
            }
            ops.add(s);
        }
        return ops.toArray(String[]::new);
    }

    private static Resultado politica(Tx tx, DocumentoYaml d, String actor, boolean restaurar) throws SQLException {
        soloCampos(d.spec, Set.of("databaseService", "accessProfile", "operations"), "spec");
        String servicio = texto(d.spec, "databaseService", null);
        String perfil = texto(d.spec, "accessProfile", null);
        String[] ops = operaciones(d.spec);
        String nombre = servicio + "/" + perfil;
        tx.ejecutar("INSERT INTO go_security.role_policy VALUES (?, ?) ON CONFLICT DO NOTHING", servicio, perfil);
        if (restaurar) {
            for (Object o : DocumentoYaml.lista(d.status, "versions")) {
                Map<String, Object> v = mapa(o, "status.versions");
                tx.ejecutar("""
                        INSERT INTO go_security.policy_version (database_service, access_profile, version, operations, state,
                               created_by, created_at, approved_by, approved_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::timestamptz)""",
                        servicio, perfil, DocumentoYaml.entero(v, "version", null), operaciones(v), texto(v, "state", null),
                        texto(v, "createdBy", null), instante(v, "createdAt", null), v.get("approvedBy"),
                        v.containsKey("approvedAt") ? instante(v, "approvedAt", null) : null);
            }
            return new Resultado(nombre, "crea");
        }
        // Igual a la activa o al último borrador: no hay nada que proponer.
        boolean igual = tx.uno("""
                SELECT bool_or(operations = ?) FROM (
                    SELECT operations FROM go_security.policy_version WHERE database_service = ? AND access_profile = ? AND state = 'active'
                    UNION ALL
                    (SELECT operations FROM go_security.policy_version WHERE database_service = ? AND access_profile = ? AND state = 'draft'
                      ORDER BY version DESC LIMIT 1)) v""", r -> r.getBoolean(1), ops, servicio, perfil, servicio, perfil).orElse(false);
        if (igual) {
            return new Resultado(nombre, null);
        }
        int version = tx.uno("""
                INSERT INTO go_security.policy_version (database_service, access_profile, version, operations, created_by)
                SELECT ?, ?, coalesce(max(version), 0) + 1, ?, ? FROM go_security.policy_version
                 WHERE database_service = ? AND access_profile = ? RETURNING version""",
                r -> r.getInt(1), servicio, perfil, ops, actor, servicio, perfil).orElseThrow();
        return new Resultado(nombre, "crea el borrador " + version + " de");
    }

    private static Resultado concesion(Tx tx, DocumentoYaml d, String actor, boolean restaurar) throws SQLException {
        soloCampos(d.spec, GRANT, "spec");
        String nombre = texto(d.spec, "name", null);
        if (!restaurar) {
            Optional<Map<String, Object>> previa = tx.uno(SQL_GRANT + " WHERE name = ?", ProcesoDefiniciones::specConcesion, nombre);
            if (previa.isPresent()) {
                Map<String, Object> pedida = new LinkedHashMap<>(previa.get());
                pedida.putAll(d.spec);
                for (String f : List.of("validFrom", "expiresAt")) {
                    pedida.put(f, instante(pedida, f, null).toString());
                }
                if (!pedida.equals(previa.get())) {
                    throw new IllegalArgumentException("la concesión '" + nombre + "' ya existe con otro alcance: usa otro nombre para pedirla");
                }
                return new Resultado(nombre, null);
            }
        }
        solicitar(tx, nombre, d.spec, restaurar ? texto(d.status, "requestedBy", null) : actor, restaurar ? d.status : Map.of());
        return new Resultado(nombre, restaurar ? "crea" : "solicita");
    }

    /** Guarda una solicitud. {@code status} solo trae algo al restaurar. */
    static void solicitar(Tx tx, String nombre, Map<String, Object> spec, String pide, Map<String, Object> status) throws SQLException {
        Instant desde = instante(spec, "validFrom", null);
        tx.ejecutar("""
                INSERT INTO go_governance.service_grant (name, application, workload, environment, tenant, database_service,
                       access_profile, access_mode, justification, valid_from, expires_at, requested_by, state, requested_at,
                       approved_by, approved_at, approved_target, policy_version)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, coalesce(?::timestamptz, clock_timestamp()), ?, ?::timestamptz, ?, ?::integer)""",
                nombre, texto(spec, "application", null), texto(spec, "workload", null), texto(spec, "environment", null),
                texto(spec, "tenant", null), texto(spec, "databaseService", null), texto(spec, "accessProfile", null),
                texto(spec, "accessMode", "user"), texto(spec, "justification", null), desde, instante(spec, "expiresAt", null), pide,
                status.isEmpty() ? "requested" : texto(status, "state", null),
                status.containsKey("requestedAt") ? instante(status, "requestedAt", null) : null, status.get("approvedBy"),
                status.containsKey("approvedAt") ? instante(status, "approvedAt", null) : null, status.get("approvedTarget"),
                status.get("policyVersion"));
        if (status.containsKey("decisions")) {
            for (Object o : DocumentoYaml.lista(status, "decisions")) {
                Map<String, Object> m = mapa(o, "status.decisions");
                tx.ejecutar("INSERT INTO go_governance.grant_approval (grant_name, decision, decided_by, decided_at, reason) VALUES (?, ?, ?, ?, ?)",
                        nombre, texto(m, "decision", null), texto(m, "decidedBy", null), instante(m, "decidedAt", null), texto(m, "reason", null));
            }
        }
    }

    // ---------- Exportar ----------

    /** Todo, en orden fijo: dos exportaciones iguales son el mismo texto, y sirven para comparar en git. */
    public String exportar(Actor actor) {
        actor.exigirRol(Actor.ADMIN, Actor.AUDITOR);
        actor.exigirTodas();
        return bd.enTx(tx -> {
            String s = exportar(tx);
            tx.auditar(actor.usuario(), "EXPORT", "todo", "ok", null);
            return s;
        });
    }

    private static String exportar(Tx tx) throws SQLException {
        tx.ejecutar("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ");
        List<String> sueltas = tx.lista("SELECT empresa FROM go_empresa EXCEPT SELECT tenant FROM go_registry.tenant ORDER BY 1", r -> r.getString(1));
        if (!sueltas.isEmpty()) {
            throw new IllegalArgumentException("estas empresas no tienen organización; impórtalas con kind Tenant antes de exportar: " + sueltas);
        }
        List<Map<String, Object>> docs = new ArrayList<>();
        for (String kind : Definicion.ORDEN) {
            switch (kind) {
                case "Workload" -> {
                    for (Map<String, Object> spec : filas(tx, Definicion.POR_KIND.get(kind))) {
                        docs.add(conIdentidades(tx, spec));
                    }
                }
                case "RolePolicy" -> docs.addAll(tx.lista(
                        "SELECT database_service, access_profile FROM go_security.role_policy ORDER BY database_service COLLATE \"C\", access_profile COLLATE \"C\"",
                        r -> politica(tx, r.getString(1), r.getString(2))));
                case "ServiceGrant" -> docs.addAll(tx.lista(SQL_GRANT + " ORDER BY name COLLATE \"C\"",
                        r -> documento(kind, specConcesion(r), estadoConcesion(tx, r))));
                default -> filas(tx, Definicion.POR_KIND.get(kind)).forEach(s -> docs.add(documento(kind, s, Map.of())));
            }
        }
        return DocumentoYaml.escribir(docs);
    }

    private static List<Map<String, Object>> filas(Tx tx, Definicion def) throws SQLException {
        List<Campo> campos = def.campos();
        return tx.lista(def.consultar(), r -> {
            Map<String, Object> m = new LinkedHashMap<>();
            for (int i = 0; i < campos.size(); i++) {
                m.put(campos.get(i).yaml(), switch (campos.get(i).tipo()) {
                    case TEXTO -> r.getString(i + 1);
                    case ENTERO -> r.getLong(i + 1);
                    case LOGICO -> r.getBoolean(i + 1);
                });
            }
            return m;
        });
    }

    private static Map<String, Object> conIdentidades(Tx tx, Map<String, Object> spec) throws SQLException {
        List<Map<String, Object>> ids = new ArrayList<>();
        List<Map<String, Object>> estado = new ArrayList<>();
        tx.lista("SELECT environment, spiffe_id, active, registered_by, registered_at FROM go_registry.workload_identity"
                + " WHERE application = ? AND workload = ? ORDER BY spiffe_id COLLATE \"C\"", r -> {
            Map<String, Object> i = new LinkedHashMap<>();
            i.put("environment", r.getString(1));
            i.put("spiffeId", r.getString(2));
            i.put("active", r.getBoolean(3));
            ids.add(i);
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("spiffeId", r.getString(2));
            e.put("registeredBy", r.getString(4));
            e.put("registeredAt", fecha(r, 5));
            estado.add(e);
            return 0;
        }, spec.get("application"), spec.get("workload"));
        spec.put("identities", ids);
        return documento("Workload", spec, Map.of("identities", estado));
    }

    private static Map<String, Object> politica(Tx tx, String servicio, String perfil) throws SQLException {
        List<Map<String, Object>> versiones = tx.lista("""
                SELECT version, state, operations, created_by, created_at, approved_by, approved_at FROM go_security.policy_version
                 WHERE database_service = ? AND access_profile = ? ORDER BY version""", r -> {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("version", r.getInt(1));
            v.put("state", r.getString(2));
            v.put("operations", Arrays.asList((String[]) r.getArray(3).getArray()));
            v.put("createdBy", r.getString(4));
            v.put("createdAt", fecha(r, 5));
            siHay(v, "approvedBy", r.getString(6));
            siHay(v, "approvedAt", fecha(r, 7));
            return v;
        }, servicio, perfil);
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("databaseService", servicio);
        spec.put("accessProfile", perfil);
        // Lo que rige; si nada está activo, lo último propuesto.
        spec.put("operations", versiones.stream().filter(v -> v.get("state").equals("active")).findFirst()
                .or(() -> versiones.reversed().stream().findFirst()).map(v -> v.get("operations")).orElse(List.of()));
        return documento("RolePolicy", spec, Map.of("versions", versiones));
    }

    static final String SQL_GRANT = """
            SELECT name, application, workload, environment, tenant, database_service, access_profile, access_mode, justification,
                   valid_from, expires_at, state, requested_by, requested_at, approved_by, approved_at, approved_target, policy_version
              FROM go_governance.service_grant""";

    static Map<String, Object> specConcesion(ResultSet r) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        List<String> textos = List.of("name", "application", "workload", "environment", "tenant", "databaseService", "accessProfile",
                "accessMode", "justification");
        for (int i = 0; i < textos.size(); i++) {
            m.put(textos.get(i), r.getString(i + 1));
        }
        m.put("validFrom", fecha(r, 10));
        m.put("expiresAt", fecha(r, 11));
        return m;
    }

    static Map<String, Object> estadoConcesion(Tx tx, ResultSet r) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("state", r.getString(12));
        m.put("requestedBy", r.getString(13));
        m.put("requestedAt", fecha(r, 14));
        siHay(m, "approvedBy", r.getString(15));
        siHay(m, "approvedAt", fecha(r, 16));
        siHay(m, "approvedTarget", r.getString(17));
        siHay(m, "policyVersion", r.getObject(18));
        List<Map<String, Object>> decisiones = tx.lista("SELECT decision, decided_by, decided_at, reason FROM go_governance.grant_approval"
                + " WHERE grant_name = ? ORDER BY id", f -> {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("decision", f.getString(1));
            d.put("decidedBy", f.getString(2));
            d.put("decidedAt", fecha(f, 3));
            d.put("reason", f.getString(4));
            return d;
        }, r.getString(1));
        siHay(m, "decisions", decisiones.isEmpty() ? null : decisiones);
        return m;
    }

    private static void siHay(Map<String, Object> m, String campo, Object v) {
        if (v != null) {
            m.put(campo, v);
        }
    }

    private static String fecha(ResultSet r, int columna) throws SQLException {
        Timestamp t = r.getTimestamp(columna);
        return t == null ? null : t.toInstant().toString();
    }
}
