package com.jofrantoba.go.gobierno.proceso;

import com.jofrantoba.go.contracts.dto.AmbitoAcceso;
import com.jofrantoba.go.contracts.dto.Autorizacion;
import com.jofrantoba.go.gobierno.repositorio.Bd;
import com.jofrantoba.go.gobierno.repositorio.Bd.Tx;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Decide si un componente, <b>identificado por su certificado</b>, puede usar un servicio. Por defecto, no. Exige a la vez:
 * identidad, componente, aplicación, servicio, empresa, base y pool activos; concesión activa y vigente, aprobada
 * después de registrar la identidad y para el destino de hoy; y política activa.
 *
 * <p>Las operaciones son las que están en la política aprobada con la concesión <b>y</b> en la activa: recortar una
 * política rige al momento; ampliarla exige aprobar la concesión otra vez.
 */
public final class ProcesoAutorizar {

    /** La única definición de "tiene acceso". La usan también las credenciales, para que no puedan diferir. */
    static final String CONCESION_VIGENTE = """

              FROM go_registry.workload_identity i
              JOIN go_registry.workload w ON w.application = i.application AND w.workload = i.workload AND w.active
              JOIN go_registry.application a ON a.application = i.application AND a.active
              JOIN go_governance.service_grant g ON g.application = i.application AND g.workload = i.workload
                   AND g.environment = i.environment AND g.state = 'active' AND g.approved_at >= i.registered_at
                   AND g.valid_from <= now() AND g.expires_at > now()
              JOIN go_catalog.effective_binding b ON b.tenant = g.tenant AND b.environment = g.environment
                   AND b.database_service = g.database_service AND b.access_profile = g.access_profile AND b.target = g.approved_target
              JOIN go_security.policy_version aprobada ON aprobada.database_service = g.database_service
                   AND aprobada.access_profile = g.access_profile AND aprobada.version = g.policy_version
              JOIN go_security.policy_version activa ON activa.database_service = g.database_service
                   AND activa.access_profile = g.access_profile AND activa.state = 'active'
            """;

    private static final String SQL = """
            SELECT g.name, i.application || '/' || i.workload, i.environment, b.data_source,
                   ARRAY(SELECT unnest(aprobada.operations) INTERSECT SELECT unnest(activa.operations)),
                   activa.version, g.expires_at, extract(epoch FROM g.expires_at - now()) * 1000""" + CONCESION_VIGENTE + """
             WHERE i.spiffe_id = ? AND i.active
               AND g.tenant = ? AND g.database_service = ? AND g.access_profile = ? AND g.access_mode = ?
             ORDER BY g.approved_at, g.name LIMIT 1""";

    /** Solo para la auditoría: por qué no. A la aplicación no se le dice. */
    private static final String SQL_MOTIVO = """
            SELECT CASE WHEN i.spiffe_id IS NULL THEN 'identidad no registrada o inactiva'
                        WHEN g.name IS NULL THEN 'sin concesión para ' || i.application || '/' || i.workload || ' en ' || i.environment
                        WHEN g.state <> 'active' THEN 'concesión ' || g.name || ' ' || g.state
                        WHEN g.expires_at <= now() OR g.valid_from > now() THEN 'concesión ' || g.name || ' fuera de vigencia'
                        WHEN g.approved_at < i.registered_at THEN 'identidad registrada después de aprobar ' || g.name
                        WHEN b.target IS NULL THEN 'servicio, base o pool inactivo'
                        WHEN b.target <> g.approved_target THEN 'el destino cambió desde que se aprobó ' || g.name
                        ELSE 'componente, aplicación o política inactivos' END
              FROM (SELECT 1) x
              LEFT JOIN go_registry.workload_identity i ON i.spiffe_id = ? AND i.active
              LEFT JOIN go_governance.service_grant g ON g.application = i.application AND g.workload = i.workload
                   AND g.environment = i.environment AND g.tenant = ? AND g.database_service = ? AND g.access_profile = ? AND g.access_mode = ?
              LEFT JOIN go_catalog.effective_binding b ON b.tenant = g.tenant AND b.environment = g.environment
                   AND b.database_service = g.database_service AND b.access_profile = g.access_profile
             ORDER BY (g.state = 'active') DESC NULLS LAST, g.expires_at DESC NULLS LAST LIMIT 1""";

    private static final int MAXIMO = 500;

    private final Bd bd;
    private final Duration vigencia;

    /** Última decisión de cada quien: la aplicación pregunta cada pocos segundos y solo se auditan los cambios. */
    private final Map<List<Object>, String> ultimas = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<List<Object>, String> e) {
            return size() > 10_000;
        }
    });

    /** @param vigencia cuánto puede seguir una aplicación sin poder consultar este servicio */
    public ProcesoAutorizar(Bd bd, Duration vigencia) {
        this.bd = bd;
        this.vigencia = vigencia;
    }

    public List<Optional<Autorizacion>> autorizar(String spiffeId, List<AmbitoAcceso> ambitos) {
        if (ambitos.size() > MAXIMO) {
            throw new IllegalArgumentException("máximo " + MAXIMO + " ámbitos por consulta");
        }
        Map<List<Object>, String> nuevas = new LinkedHashMap<>();
        List<Optional<Autorizacion>> salida = bd.enTx(tx -> {
            List<Optional<Autorizacion>> l = new ArrayList<>();
            for (AmbitoAcceso a : ambitos) {
                Optional<Autorizacion> r = decidir(tx, spiffeId, a);
                l.add(r);
                String resumen = r.map(x -> "permitido " + x.concesion() + " política " + x.versionPolitica())
                        .orElse("denegado");
                List<Object> clave = List.of(spiffeId, a);
                if (!resumen.equals(ultimas.get(clave))) {
                    tx.auditar(spiffeId, "AUTHORIZE", a.empresa() + "/" + a.servicio() + "/" + a.perfil() + (a.maquina() ? "/machine" : ""),
                            r.isPresent() ? "ok" : "denied", r.isPresent() ? resumen : tx.uno(SQL_MOTIVO, f -> f.getString(1), args(spiffeId, a)).orElse(""));
                    nuevas.put(clave, resumen);
                }
            }
            return l;
        });
        ultimas.putAll(nuevas); // después de confirmar: si la auditoría no se guardó, se reintenta
        return salida;
    }

    private static Object[] args(String spiffeId, AmbitoAcceso a) {
        return new Object[]{spiffeId, a.empresa(), a.servicio(), a.perfil(), a.maquina() ? "machine" : "user"};
    }

    private Optional<Autorizacion> decidir(Tx tx, String spiffeId, AmbitoAcceso a) throws SQLException {
        return tx.uno(SQL, r -> new Autorizacion(r.getString(1), r.getString(2), r.getString(3), r.getString(4),
                Set.of((String[]) r.getArray(5).getArray()), r.getInt(6), r.getTimestamp(7).toInstant(),
                Duration.ofMillis(Math.min(vigencia.toMillis(), r.getLong(8)))), args(spiffeId, a));
    }

    /** Un intento de administración rechazado también deja rastro. */
    public void auditarRechazo(String quien, String que, String motivo) {
        bd.enTx(tx -> {
            tx.auditar(quien, "ADMIN", que, "denied", motivo);
            return null;
        });
    }
}
