package com.jofrantoba.go.gobierno.proceso;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static com.jofrantoba.go.gobierno.proceso.Definicion.Tipo.ENTERO;
import static com.jofrantoba.go.gobierno.proceso.Definicion.Tipo.LOGICO;
import static com.jofrantoba.go.gobierno.proceso.Definicion.Tipo.TEXTO;

/**
 * Correspondencia entre un tipo de documento YAML y sus tablas. Un campo nuevo se agrega aquí y en el SQL, y ya se
 * importa y se exporta; la prueba de ida y vuelta falla si se olvida.
 */
record Definicion(String kind, List<Tabla> tablas) {

    enum Tipo { TEXTO, ENTERO, LOGICO }

    /** @param porDefecto {@code null} = obligatorio */
    record Campo(String yaml, String columna, Tipo tipo, boolean clave, Object porDefecto) {
    }

    record Tabla(String nombre, List<Campo> campos) {

        String insertar() {
            String columnas = campos.stream().map(Campo::columna).collect(Collectors.joining(", "));
            String claves = campos.stream().filter(Campo::clave).map(Campo::columna).collect(Collectors.joining(", "));
            List<String> resto = campos.stream().filter(c -> !c.clave()).map(Campo::columna).toList();
            String sql = "INSERT INTO " + nombre + " AS t (" + columnas + ") VALUES ("
                    + campos.stream().map(c -> "?").collect(Collectors.joining(", ")) + ") ON CONFLICT (" + claves + ") DO ";
            if (resto.isEmpty()) {
                return sql + "NOTHING RETURNING true";
            }
            return sql + "UPDATE SET " + resto.stream().map(c -> c + " = EXCLUDED." + c).collect(Collectors.joining(", "))
                    + " WHERE " + resto.stream().map(c -> "t." + c + " IS DISTINCT FROM EXCLUDED." + c)
                    .collect(Collectors.joining(" OR ")) + " RETURNING xmax = 0";
        }
    }

    /** Sin repetir los campos que van a dos tablas. */
    List<Campo> campos() {
        List<Campo> l = new ArrayList<>();
        for (Tabla t : tablas) {
            t.campos().stream().filter(c -> l.stream().noneMatch(x -> x.yaml().equals(c.yaml()))).forEach(l::add);
        }
        return l;
    }

    /** Las tablas de un mismo tipo se unen por su clave, que es la primera columna de cada una. */
    String consultar() {
        String columnas = campos().stream().map(c -> {
            for (int i = 0; i < tablas.size(); i++) {
                if (tablas.get(i).campos().contains(c)) {
                    return "t" + i + "." + c.columna();
                }
            }
            throw new IllegalStateException(c.yaml());
        }).collect(Collectors.joining(", "));
        StringBuilder desde = new StringBuilder(tablas.getFirst().nombre() + " t0");
        for (int i = 1; i < tablas.size(); i++) {
            desde.append(" LEFT JOIN ").append(tablas.get(i).nombre()).append(" t").append(i).append(" ON t").append(i).append('.')
                    .append(tablas.get(i).campos().getFirst().columna()).append(" = t0.").append(tablas.getFirst().campos().getFirst().columna());
        }
        return "SELECT " + columnas + " FROM " + desde + " ORDER BY "
                + tablas.getFirst().campos().stream().filter(Campo::clave).map(c -> "t0." + c.columna() + " COLLATE \"C\"")
                .collect(Collectors.joining(", ")).replace("t0.puerto COLLATE \"C\"", "t0.puerto");
    }

    private static Campo k(String yaml, String columna) {
        return new Campo(yaml, columna, TEXTO, true, null);
    }

    private static Campo t(String yaml, String columna) {
        return new Campo(yaml, columna, TEXTO, false, null);
    }

    private static Campo n(String yaml, String columna) {
        return new Campo(yaml, columna, ENTERO, false, null);
    }

    private static Campo activo(String columna) {
        return new Campo("active", columna, LOGICO, false, true);
    }

    private static final Campo DESCRIPCION = new Campo("description", "description", TEXTO, false, "");

    private static Definicion de(String kind, String tabla, Campo... campos) {
        return new Definicion(kind, List.of(new Tabla(tabla, List.of(campos))));
    }

    /** En orden de dependencia: es el orden en que se importan y se exportan. */
    static final List<Definicion> SIMPLES = List.of(
            de("Organization", "go_registry.organization", k("organization", "organization"), DESCRIPCION),
            de("Environment", "go_registry.environment", k("environment", "environment"), DESCRIPCION),
            new Definicion("Tenant", List.of(
                    new Tabla("go_empresa", List.of(k("tenant", "empresa"), activo("activa"))),
                    new Tabla("go_registry.tenant", List.of(k("tenant", "tenant"), t("organization", "organization"))))),
            de("DatabaseServer", "go_servidor", k("engine", "motor"), k("host", "host"),
                    new Campo("port", "puerto", ENTERO, true, null), n("connectionLimit", "limite_conexiones")),
            de("DataSource", "go_fuente", k("tenant", "empresa"), k("dataSource", "fuente"), t("engine", "motor"), t("host", "host"),
                    n("port", "puerto"), t("database", "base_datos"), n("connectionLimit", "limite_conexiones"), activo("activa")),
            de("ConnectionPool", "go_definicion_pool", k("id", "id"), t("tenant", "empresa"), t("dataSource", "fuente"),
                    t("accessProfile", "rol"), t("identityMode", "modo_identidad"), t("secretRef", "secreto_ref"),
                    n("size", "tamano"), activo("activo")),
            de("Application", "go_registry.application", k("application", "application"), t("organization", "organization"),
                    DESCRIPCION, activo("active")),
            de("Workload", "go_registry.workload", k("application", "application"), k("workload", "workload"), DESCRIPCION, activo("active")),
            de("DatabaseService", "go_catalog.database_service", k("databaseService", "database_service"), DESCRIPCION, activo("active")),
            de("AccessProfile", "go_security.access_profile", k("accessProfile", "access_profile"), DESCRIPCION),
            de("ServiceBinding", "go_catalog.service_binding", k("tenant", "tenant"), k("environment", "environment"),
                    k("databaseService", "database_service"), t("dataSource", "data_source"), activo("active")));

    static final List<String> ORDEN = List.of("Organization", "Environment", "Tenant", "DatabaseServer", "DataSource", "ConnectionPool",
            "Application", "Workload", "DatabaseService", "AccessProfile", "RolePolicy", "ServiceBinding", "ServiceGrant");

    static final Map<String, Definicion> POR_KIND = SIMPLES.stream().collect(Collectors.toMap(Definicion::kind, d -> d));
}
