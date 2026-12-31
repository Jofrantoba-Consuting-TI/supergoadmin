package com.jofrantoba.go.gobierno.proceso;

import com.jofrantoba.go.cp.proceso.AccesoDenegadoException;
import com.jofrantoba.go.gobierno.repositorio.Bd;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Pedir y decidir accesos. <b>Nadie aprueba lo que pidió</b>, ni una concesión para una identidad que registró. La base
 * también lo impide.
 */
public final class ProcesoConcesiones {

    /** Duración de una concesión si la solicitud no la indica. */
    private static final Duration POR_DEFECTO = Duration.ofDays(180);

    public enum Decision {
        APPROVE("requested", "active"), REJECT("requested", "rejected"), SUSPEND("active", "suspended"),
        REACTIVATE("suspended", "active"), REVOKE(null, "revoked");

        private final String desde; // null = cualquiera; la base rechaza lo que no corresponde
        private final String hasta;

        Decision(String desde, String hasta) {
            this.desde = desde;
            this.hasta = hasta;
        }
    }

    private final Bd bd;

    public ProcesoConcesiones(Bd bd) {
        this.bd = bd;
    }

    /** Recibe un {@code ServiceGrantRequest}; el nombre y quién pide los pone el servicio. */
    public String solicitar(Actor actor, String yaml) {
        actor.exigirRol(Actor.SOLICITANTE);
        List<DocumentoYaml> docs = DocumentoYaml.leer(yaml);
        if (docs.size() != 1 || !docs.getFirst().kind.equals("ServiceGrantRequest")) {
            throw new IllegalArgumentException("se espera un solo documento ServiceGrantRequest");
        }
        Map<String, Object> spec = new LinkedHashMap<>(docs.getFirst().spec);
        DocumentoYaml.soloCampos(spec, Set.of("application", "workload", "environment", "tenant", "databaseService", "accessProfile",
                "accessMode", "justification", "validFrom", "expiresAt"), "spec");
        actor.exigirEmpresa(DocumentoYaml.texto(spec, "tenant", null));
        Instant desde = DocumentoYaml.instante(spec, "validFrom", Instant.now().truncatedTo(ChronoUnit.SECONDS));
        spec.put("validFrom", desde);
        spec.putIfAbsent("expiresAt", desde.plus(POR_DEFECTO));
        String nombre = "grant-" + UUID.randomUUID().toString().substring(0, 13);
        return bd.enTx(tx -> {
            ProcesoDefiniciones.solicitar(tx, nombre, spec, actor.usuario(), Map.of());
            tx.auditar(actor.usuario(), "GRANT_REQUEST", nombre, "ok", null);
            return nombre;
        });
    }

    /** Las concesiones de la empresa del actor, con su estado y a dónde llevan hoy. */
    public List<Map<String, Object>> listar(Actor actor, String estado) {
        actor.exigirRol(Actor.ADMIN, Actor.APROBADOR, Actor.AUDITOR, Actor.SOLICITANTE);
        return bd.enTx(tx -> tx.lista(ProcesoDefiniciones.SQL_GRANT
                + " WHERE (? = '*' OR tenant = ?) AND (?::text IS NULL OR state = ?) ORDER BY requested_at DESC LIMIT 1000", r -> {
            Map<String, Object> m = ProcesoDefiniciones.specConcesion(r);
            m.put("status", ProcesoDefiniciones.estadoConcesion(tx, r));
            m.put("currentTarget", tx.uno("SELECT target FROM go_catalog.effective_binding"
                            + " WHERE tenant = ? AND environment = ? AND database_service = ? AND access_profile = ?", f -> f.getString(1),
                    m.get("tenant"), m.get("environment"), m.get("databaseService"), m.get("accessProfile")).orElse(null));
            return m;
        }, actor.empresa(), actor.empresa(), estado, estado));
    }

    private record Fila(String application, String workload, String environment, String tenant, String servicio, String perfil,
                        String estado, String pidio, boolean vencida) {
    }

    public void decidir(Actor actor, String nombre, Decision decision, String motivo) {
        boolean concede = decision == Decision.APPROVE || decision == Decision.REACTIVATE;
        if (concede || decision == Decision.REJECT) {
            actor.exigirAprobador();
        } else {
            actor.exigirRol(Actor.APROBADOR, Actor.ADMIN); // cortar es siempre más fácil que conceder
        }
        if (motivo == null || motivo.isBlank()) {
            throw new IllegalArgumentException("falta el motivo");
        }
        bd.enTx(tx -> {
            Fila g = tx.uno("SELECT application, workload, environment, tenant, database_service, access_profile, state, requested_by,"
                            + " expires_at <= now() FROM go_governance.service_grant WHERE name = ? FOR UPDATE",
                    r -> new Fila(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5), r.getString(6),
                            r.getString(7), r.getString(8), r.getBoolean(9)), nombre)
                    .orElseThrow(() -> new IllegalArgumentException("no existe la concesión '" + nombre + "'"));
            actor.exigirEmpresa(g.tenant);
            if (decision.desde != null && !decision.desde.equals(g.estado)) {
                throw new IllegalArgumentException("la concesión está '" + g.estado + "', no '" + decision.desde + "'");
            }
            if (concede) {
                aprobar(tx, actor, nombre, g);
            } else {
                tx.ejecutar("UPDATE go_governance.service_grant SET state = ? WHERE name = ?", decision.hasta, nombre);
            }
            String d = decision.name().toLowerCase(java.util.Locale.ROOT);
            tx.ejecutar("INSERT INTO go_governance.grant_approval (grant_name, decision, decided_by, reason) VALUES (?, ?, ?, ?)",
                    nombre, d, actor.usuario(), motivo);
            tx.auditar(actor.usuario(), "GRANT_" + decision.name(), nombre, "ok", motivo);
            return null;
        });
    }

    /** Fija lo que se aprueba: el destino de hoy y la política activa de hoy. */
    private static void aprobar(Bd.Tx tx, Actor actor, String nombre, Fila g) throws java.sql.SQLException {
        if (g.pidio.equals(actor.usuario())) {
            throw new AccesoDenegadoException("quien pide una concesión no puede aprobarla");
        }
        if (g.vencida) {
            throw new IllegalArgumentException("la concesión ya venció: hay que pedir otra");
        }
        List<String> registraron = tx.lista("SELECT registered_by FROM go_registry.workload_identity"
                + " WHERE application = ? AND workload = ? AND environment = ? AND active", r -> r.getString(1), g.application, g.workload, g.environment);
        if (registraron.isEmpty()) {
            throw new IllegalArgumentException("el componente no tiene ninguna identidad activa en ese entorno");
        }
        if (registraron.contains(actor.usuario())) {
            throw new AccesoDenegadoException("quien registró la identidad del componente no puede aprobar su concesión");
        }
        String destino = tx.uno("SELECT target FROM go_catalog.effective_binding"
                        + " WHERE tenant = ? AND environment = ? AND database_service = ? AND access_profile = ?", r -> r.getString(1),
                g.tenant, g.environment, g.servicio, g.perfil)
                .orElseThrow(() -> new IllegalArgumentException("el servicio no tiene una base y un pool activos para ese entorno y perfil"));
        Integer version = tx.uno("SELECT version FROM go_security.policy_version"
                        + " WHERE database_service = ? AND access_profile = ? AND state = 'active'", r -> r.getInt(1), g.servicio, g.perfil)
                .orElseThrow(() -> new IllegalArgumentException("la política del servicio y perfil no está aprobada"));
        tx.ejecutar("UPDATE go_governance.service_grant SET state = 'active', approved_by = ?, approved_at = clock_timestamp(),"
                + " approved_target = ?, policy_version = ? WHERE name = ?", actor.usuario(), destino, version, nombre);
    }

    /** Activa un borrador y retira la versión anterior. */
    public void aprobarPolitica(Actor actor, String servicio, String perfil, int version, String motivo) {
        actor.exigirAprobador();
        actor.exigirTodas();
        bd.enTx(tx -> {
            tx.lista("SELECT 1 FROM go_security.role_policy WHERE database_service = ? AND access_profile = ? FOR UPDATE", r -> 0, servicio, perfil);
            String autor = tx.uno("SELECT created_by FROM go_security.policy_version WHERE database_service = ? AND access_profile = ?"
                            + " AND version = ? AND state = 'draft'", r -> r.getString(1), servicio, perfil, version)
                    .orElseThrow(() -> new IllegalArgumentException("no hay un borrador " + version + " de esa política"));
            if (autor.equals(actor.usuario())) {
                throw new AccesoDenegadoException("quien propone una política no puede aprobarla");
            }
            tx.ejecutar("UPDATE go_security.policy_version SET state = 'retired' WHERE database_service = ? AND access_profile = ? AND state = 'active'",
                    servicio, perfil);
            tx.ejecutar("UPDATE go_security.policy_version SET state = 'active', approved_by = ?, approved_at = clock_timestamp()"
                    + " WHERE database_service = ? AND access_profile = ? AND version = ?", actor.usuario(), servicio, perfil, version);
            tx.auditar(actor.usuario(), "POLICY_APPROVE", servicio + "/" + perfil + "/" + version, "ok", motivo);
            return null;
        });
    }
}
