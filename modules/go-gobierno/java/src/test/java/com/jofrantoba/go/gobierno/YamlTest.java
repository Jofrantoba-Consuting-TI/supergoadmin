package com.jofrantoba.go.gobierno;

import com.jofrantoba.go.cp.proceso.AccesoDenegadoException;
import com.jofrantoba.go.gobierno.proceso.Actor;
import com.jofrantoba.go.gobierno.proceso.ProcesoConcesiones;
import com.jofrantoba.go.gobierno.proceso.ProcesoConcesiones.Decision;
import com.jofrantoba.go.gobierno.proceso.ProcesoDefiniciones;
import com.jofrantoba.go.gobierno.repositorio.Bd;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** El modelo y el YAML dicen lo mismo, y ninguno permite saltarse la aprobación. */
class YamlTest {

    private static Lab lab;
    private static int n;
    private String base;
    private Bd bd;
    private ProcesoDefiniciones yaml;
    private ProcesoConcesiones concesiones;

    @BeforeAll
    static void arriba() throws Exception {
        lab = new Lab();
    }

    @AfterAll
    static void abajo() {
        lab.close();
    }

    private void nueva() throws Exception {
        base = "gob" + ++n;
        bd = lab.gobierno(base);
        yaml = new ProcesoDefiniciones(bd);
        concesiones = new ProcesoConcesiones(bd);
    }

    private String exportar() {
        return yaml.exportar(Lab.ADMIN);
    }

    /** Todo el contenido, menos la auditoría y los números internos. */
    private Map<String, String> contenido() throws SQLException {
        Map<String, String> m = new TreeMap<>();
        try (Connection c = lab.admin(base); var s = c.createStatement(); var r = s.executeQuery(
                "SELECT table_schema || '.' || table_name FROM information_schema.tables WHERE table_type = 'BASE TABLE'"
                        + " AND (table_schema LIKE 'go\\_%' OR table_name LIKE 'go\\_%') AND table_schema NOT IN ('go_audit', 'go_runtime')")) {
            while (r.next()) {
                m.put(r.getString(1), Lab.uno(c, "SELECT string_agg(f::text, E'\\n' ORDER BY f::text) FROM (SELECT to_jsonb(t)"
                        + (r.getString(1).endsWith("grant_approval") ? " - 'id'" : "") + " AS f FROM " + r.getString(1) + " t) x"));
            }
        }
        return m;
    }

    private String estado() throws SQLException {
        try (Connection c = lab.admin(base)) {
            return Lab.uno(c, "SELECT g.state || '/' || p.state FROM go_governance.service_grant g, go_security.policy_version p");
        }
    }

    @Test
    void ida_y_vuelta_sin_perder_nada() throws Exception {
        nueva();
        yaml.importar(Lab.ADMIN, Lab.ejemplo() + """
                ---
                apiVersion: governance.supergoadmin.io/v1alpha1
                kind: DatabaseServer
                spec: {engine: POSTGRESQL, host: db-prod, port: 5432, connectionLimit: 100}
                ---
                apiVersion: governance.supergoadmin.io/v1alpha1
                kind: AccessProfile
                spec: {accessProfile: "yes", description: "comillas \\" y ñ, 007"}
                """, false);
        concesiones.aprobarPolitica(Lab.APROBADOR, "operaciones", "read-write", 1, "revisada");
        Actor carla = new Actor("carla", "norte", Set.of(Actor.APROBADOR));
        concesiones.decidir(carla, "grant-001", Decision.APPROVE, "necesaria");
        concesiones.decidir(carla, "grant-001", Decision.SUSPEND, "revisión");
        yaml.importar(Lab.ADMIN, politica("[PAGO_CONSULTAR]"), false);
        String original = exportar();
        Map<String, String> filas = contenido();
        assertTrue(filas.values().stream().noneMatch(java.util.Objects::isNull), "ninguna tabla queda sin probar: " + filas);

        assertEquals(List.of(), yaml.importar(Lab.ADMIN, original, false), "importar lo exportado no cambia nada");
        assertEquals(filas, contenido());

        nueva();
        yaml.restaurar("local:prueba", original);
        assertEquals(filas, contenido(), "la restauración es idéntica fila por fila");
        assertEquals(original, exportar(), "y su exportación, letra por letra");
        assertThrows(IllegalArgumentException.class, () -> yaml.restaurar("local:prueba", original), "solo en una base vacía");
    }

    @Test
    void un_yaml_no_puede_aprobarse_a_si_mismo() throws Exception {
        nueva();
        yaml.importar(Lab.ADMIN, Lab.ejemplo(), false);
        concesiones.aprobarPolitica(Lab.APROBADOR, "operaciones", "read-write", 1, "revisada");
        concesiones.decidir(Lab.APROBADOR, "grant-001", Decision.APPROVE, "necesaria");
        assertEquals("active/active", estado());
        String aprobado = exportar();
        nueva(); // otra instalación
        yaml.importar(Lab.ADMIN, aprobado, false);
        assertEquals("requested/draft", estado(), "las aprobaciones del archivo no cuentan");
    }

    private static String politica(String ops) {
        return """
                apiVersion: governance.supergoadmin.io/v1alpha1
                kind: RolePolicy
                spec: {databaseService: operaciones, accessProfile: read-write, operations: %s}
                """.formatted(ops);
    }

    private void rechaza(String que, String documento) throws SQLException {
        Map<String, String> antes = contenido();
        var e = assertThrows(IllegalArgumentException.class, () -> yaml.importar(Lab.ADMIN, documento, false), que);
        System.out.println("[GO-YAML] " + que + ": " + e.getMessage());
        assertEquals(antes, contenido(), que + ": no debe quedar nada a medias");
    }

    @Test
    void lo_dudoso_se_rechaza_entero() throws Exception {
        nueva();
        String v = "apiVersion: governance.supergoadmin.io/v1alpha1\nkind: ";
        String env = v + "Environment\nspec: {environment: dev}\n---\n";
        assertEquals(14, yaml.importar(Lab.ADMIN, Lab.ejemplo() + "---\n" + env.replace("---\n", ""), true).size(), "simular informa");
        assertEquals("0", contarEntornos(), "simular no guarda");
        yaml.importar(Lab.ADMIN, Lab.ejemplo(), false);
        rechaza("campo mal escrito", env + v + "Application\nspec: {application: x, organization: grupo-norte, actve: false}");
        rechaza("kind desconocido", env + v + "Aplication\nspec: {application: x}");
        rechaza("referencia inexistente", env + v + "Application\nspec: {application: x, organization: nadie}");
        rechaza("dos veces en el archivo", env + v + "Environment\nspec: {environment: dev, description: otra}");
        rechaza("clave repetida", env + v + "Environment\nspec: {environment: a, environment: b}");
        rechaza("tipo equivocado", env + v + "Application\nspec: {application: 007, organization: grupo-norte}");
        rechaza("objeto de una clase Java", env + v + "Environment\nspec: !!java.net.URL [\"http://127.0.0.1\"]");
        rechaza("otra versión", "apiVersion: v2\nkind: Environment\nspec: {environment: dev}");
        rechaza("concesión con otro alcance", Lab.ejemplo().replace("expiresAt: 2027-07-01", "expiresAt: 2099-07-01"));
        rechaza("identidad de otro componente", env + v
                + "Workload\nspec: {application: tiendapay, workload: reportes-api, identities: [{environment: prod, spiffeId: \"spiffe://prod.supergoadmin.io/tiendapay/pagos-api\"}]}");
        rechaza("motor no admitido", Lab.ejemplo().replace("engine: POSTGRESQL", "engine: DB2"));
    }

    private String contarEntornos() throws SQLException {
        try (Connection c = lab.admin(base)) {
            return Lab.uno(c, "SELECT count(*) FROM go_registry.environment");
        }
    }

    @Test
    void nadie_aprueba_lo_suyo() throws Exception {
        nueva();
        Actor todo = new Actor("ada", "*", Set.of(Actor.ADMIN, Actor.APROBADOR, Actor.SOLICITANTE));
        yaml.importar(todo, Lab.ejemplo(), false);
        assertThrows(AccesoDenegadoException.class, () -> concesiones.aprobarPolitica(todo, "operaciones", "read-write", 1, "mía"));
        assertThrows(IllegalArgumentException.class, () -> concesiones.decidir(Lab.APROBADOR, "grant-001", Decision.APPROVE, "x"), "sin política aprobada");
        concesiones.aprobarPolitica(Lab.APROBADOR, "operaciones", "read-write", 1, "revisada");
        assertThrows(AccesoDenegadoException.class, () -> concesiones.decidir(todo, "grant-001", Decision.APPROVE, "mía"));

        String pedido = Lab.ejemplo().substring(Lab.ejemplo().lastIndexOf("apiVersion")).replace("ServiceGrant", "ServiceGrantRequest").replace("  name: grant-001\n", "");
        Actor dev = new Actor("dora", "norte", Set.of(Actor.SOLICITANTE));
        String nombre = concesiones.solicitar(dev, pedido);
        assertThrows(AccesoDenegadoException.class, () -> concesiones.decidir(todo, nombre, Decision.APPROVE, "x"), "ada registró la identidad");
        assertThrows(AccesoDenegadoException.class, () -> concesiones.decidir(dev, nombre, Decision.APPROVE, "x"), "no es aprobadora");
        Actor ambos = new Actor("olga", "*", Set.of(Actor.APROBADOR, Actor.ADMIN_OPENBAO + "-pki"));
        assertThrows(AccesoDenegadoException.class, () -> concesiones.decidir(ambos, nombre, Decision.APPROVE, "x"), "administra OpenBao");
        assertThrows(AccesoDenegadoException.class, () -> concesiones.aprobarPolitica(ambos, "operaciones", "read-write", 1, "x"));
        Actor ajeno = new Actor("omar", "otra", Set.of(Actor.APROBADOR, Actor.SOLICITANTE));
        assertThrows(AccesoDenegadoException.class, () -> concesiones.decidir(ajeno, nombre, Decision.APPROVE, "x"), "gobierna otra empresa");
        assertThrows(AccesoDenegadoException.class, () -> concesiones.solicitar(ajeno, pedido));
        assertThrows(IllegalArgumentException.class, () -> concesiones.solicitar(dev, pedido + "  requestedBy: beto\n"), "quién pide no se escribe");
        assertThrows(IllegalArgumentException.class, () -> concesiones.decidir(Lab.APROBADOR, nombre, Decision.APPROVE, " "), "sin motivo");
        concesiones.decidir(Lab.APROBADOR, nombre, Decision.APPROVE, "necesaria");
        assertThrows(AccesoDenegadoException.class, () -> yaml.importar(dev, Lab.ejemplo(), false));
        assertThrows(AccesoDenegadoException.class, () -> yaml.exportar(new Actor("aldo", "norte", Set.of(Actor.AUDITOR))));
    }

    @Test
    void la_base_tambien_lo_impide() throws Exception {
        nueva();
        yaml.importar(Lab.ADMIN, Lab.ejemplo(), false);
        concesiones.aprobarPolitica(Lab.APROBADOR, "operaciones", "read-write", 1, "revisada");
        concesiones.decidir(Lab.APROBADOR, "grant-001", Decision.APPROVE, "necesaria");
        concesiones.decidir(Lab.APROBADOR, "grant-001", Decision.REVOKE, "fin");
        try (Connection c = lab.admin(base); var s = c.createStatement()) { // ni siendo superusuario
            for (String sql : List.of(
                    "UPDATE go_governance.service_grant SET state = 'active'",
                    "UPDATE go_governance.service_grant SET expires_at = expires_at + interval '1 year'",
                    "DELETE FROM go_governance.service_grant",
                    "UPDATE go_security.policy_version SET operations = '{TODO}'",
                    "UPDATE go_governance.grant_approval SET decided_by = 'otra'",
                    "DELETE FROM go_audit.audit_event",
                    "TRUNCATE go_audit.audit_event",
                    "UPDATE go_registry.workload_identity SET workload = 'otro'",
                    "INSERT INTO go_security.policy_version VALUES ('operaciones','read-write',9,'{TODO}','active','eva',now(),'eva',now())")) {
                assertThrows(SQLException.class, () -> s.execute(sql), sql);
            }
        }
        assertThrows(IllegalStateException.class, () -> bd.enTx(tx -> tx.ejecutar("DELETE FROM go_registry.workload_identity")), "el servicio no borra");
        assertThrows(IllegalStateException.class, () -> bd.enTx(tx -> tx.lista("SELECT * FROM go_audit.audit_event", r -> 0)), "ni lee la auditoría");
        assertFalse(contenido().isEmpty());
    }
}
