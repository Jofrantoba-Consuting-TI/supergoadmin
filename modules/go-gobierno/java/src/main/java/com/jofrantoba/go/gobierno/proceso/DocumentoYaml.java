package com.jofrantoba.go.gobierno.proceso;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.representer.Representer;

import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Un documento: {@code spec} es lo que se pide; {@code status}, lo que registró el servicio. Un campo desconocido es un
 * error: uno mal escrito que se ignorara podría dejar algo abierto sin que nadie lo note.
 */
final class DocumentoYaml {

    static final String VERSION = "governance.supergoadmin.io/v1alpha1";

    final int numero;
    final String kind;
    final Map<String, Object> spec;
    final Map<String, Object> status;

    private DocumentoYaml(int numero, String kind, Map<String, Object> spec, Map<String, Object> status) {
        this.numero = numero;
        this.kind = kind;
        this.spec = spec;
        this.status = status;
    }

    static List<DocumentoYaml> leer(String yaml) {
        LoaderOptions o = new LoaderOptions();
        o.setAllowDuplicateKeys(false);
        o.setMaxAliasesForCollections(10);
        o.setNestingDepthLimit(20);
        o.setCodePointLimit(5_000_000);
        List<DocumentoYaml> l = new ArrayList<>();
        try {
            for (Object crudo : new Yaml(new SafeConstructor(o)).loadAll(yaml)) {
                int n = l.size() + 1;
                if (crudo == null) {
                    continue;
                }
                Map<String, Object> d = mapa(crudo, "documento " + n);
                soloCampos(d, Set.of("apiVersion", "kind", "spec", "status"), "documento " + n);
                if (!VERSION.equals(d.get("apiVersion"))) {
                    throw new IllegalArgumentException("documento " + n + ": apiVersion debe ser " + VERSION);
                }
                l.add(new DocumentoYaml(n, String.valueOf(d.get("kind")), mapa(d.get("spec"), "documento " + n + ": spec"),
                        d.get("status") == null ? Map.of() : mapa(d.get("status"), "documento " + n + ": status")));
            }
        } catch (YAMLException e) {
            throw new IllegalArgumentException("YAML no válido: " + e.getMessage().lines().limit(4).reduce((a, b) -> a + " " + b.strip()).orElse(""));
        }
        if (l.isEmpty()) {
            throw new IllegalArgumentException("el YAML no contiene ningún documento");
        }
        return l;
    }

    static Map<String, Object> documento(String kind, Map<String, Object> spec, Map<String, Object> status) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("apiVersion", VERSION);
        d.put("kind", kind);
        d.put("spec", spec);
        if (!status.isEmpty()) {
            d.put("status", status);
        }
        return d;
    }

    static String escribir(List<Map<String, Object>> documentos) {
        DumperOptions o = new DumperOptions();
        o.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        o.setExplicitStart(true);
        o.setSplitLines(false);
        o.setAllowUnicode(true);
        o.setLineBreak(DumperOptions.LineBreak.UNIX);
        o.setDereferenceAliases(true);
        return new Yaml(new Representer(o), o).dumpAll(documentos.iterator());
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> mapa(Object o, String donde) {
        if (o instanceof Map<?, ?> m && m.keySet().stream().allMatch(String.class::isInstance)) {
            return (Map<String, Object>) m;
        }
        throw new IllegalArgumentException(donde + " debe ser un objeto con campos");
    }

    static void soloCampos(Map<String, Object> m, Set<String> validos, String donde) {
        for (String c : m.keySet()) {
            if (!validos.contains(c)) {
                throw new IllegalArgumentException(donde + ": campo desconocido '" + c + "'");
            }
        }
    }

    // ---- lectura de campos, con error claro ----

    static String texto(Map<String, Object> m, String campo, String porDefecto) {
        Object v = valor(m, campo, porDefecto);
        if (v instanceof String s) {
            return s;
        }
        throw new IllegalArgumentException("'" + campo + "' debe ser texto; si parece número o sí/no, va entre comillas");
    }

    static Long entero(Map<String, Object> m, String campo, Object porDefecto) {
        Object v = valor(m, campo, porDefecto);
        if (v instanceof Integer || v instanceof Long) {
            return ((Number) v).longValue();
        }
        throw new IllegalArgumentException("'" + campo + "' debe ser un número entero");
    }

    static Boolean logico(Map<String, Object> m, String campo, Object porDefecto) {
        if (valor(m, campo, porDefecto) instanceof Boolean b) {
            return b;
        }
        throw new IllegalArgumentException("'" + campo + "' debe ser true o false");
    }

    /** Admite la fecha con o sin comillas; siempre con zona. */
    static Instant instante(Map<String, Object> m, String campo, Instant porDefecto) {
        Object v = valor(m, campo, porDefecto);
        try {
            return switch (v) {
                case Instant i -> i;
                case Date d -> d.toInstant();
                case String s -> Instant.parse(s);
                default -> throw new DateTimeException("tipo");
            };
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("'" + campo + "' debe ser una fecha como 2027-01-01T00:00:00Z");
        }
    }

    static List<?> lista(Map<String, Object> m, String campo) {
        if (valor(m, campo, null) instanceof List<?> l) {
            return l;
        }
        throw new IllegalArgumentException("'" + campo + "' debe ser una lista");
    }

    private static Object valor(Map<String, Object> m, String campo, Object porDefecto) {
        if (!m.containsKey(campo) && porDefecto != null) {
            return porDefecto;
        }
        Object v = m.get(campo);
        if (v == null) {
            throw new IllegalArgumentException("falta '" + campo + "'");
        }
        return v;
    }
}
