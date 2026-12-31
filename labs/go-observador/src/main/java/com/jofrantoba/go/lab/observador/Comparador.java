package com.jofrantoba.go.lab.observador;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** Compara la copia que mantiene Flink con cada tabla publicada, columna por columna, y el historial de tddl04. */
public final class Comparador {
    /** La BD escribe 0.00 y eso debe compararse, no 0.0. */
    private static final ObjectMapper EXACTO = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true));

    public static void main(String[] a) throws Exception {
        if (a.length == 2) {
            ritmo(Long.parseLong(a[0]), Long.parseLong(a[1]));
            return;
        }
        long limite = System.currentTimeMillis() + 1000L * Integer.parseInt(Comun.env("ESPERA", "60"));
        Map<String, Map<String, String>> verdad = new TreeMap<>();
        for (String[] f : Comun.fuentes()) {
            leer(f, verdad);
        }
        boolean bien;
        Map<String, String> salida;
        do {
            Thread.sleep(2000);
            Map<String, String> copia = new HashMap<>();
            for (String[] kv : Comun.leerTodo(Comun.COPIA)) {
                if (kv[1] == null) {
                    copia.remove(kv[0]);
                } else {
                    copia.put(kv[0], kv[1]);
                }
            }
            salida = new TreeMap<>();
            bien = comparar(verdad, copia, salida);
        } while (!bien && System.currentTimeMillis() < limite);
        salida.values().forEach(System.out::println);
        bien &= historial();
        System.out.println(bien ? "COPIA PASS" : "COPIA FAIL");
        System.exit(bien ? 0 : 1);
    }

    /** Demora entre la confirmacion en la BD y la captura, durante la carga y en un lapso igual justo antes. */
    private static void ritmo(long desde, long hasta) {
        List<List<Long>> l = List.of(new ArrayList<>(), new ArrayList<>());
        for (String[] kv : Comun.leerTodo(Comun.CRUDO)) {
            JsonNode j = Comun.leer(kv[1]);
            long ms = j.path("ts").asLong() / 1000;
            if (j.get("t").asText().equals("F") && ms >= 2 * desde - hasta && ms < hasta) {
                l.get(ms < desde ? 0 : 1).add(j.get("tc").asLong() - j.get("ts").asLong());
            }
        }
        for (int i = 0; i < 2; i++) {
            List<Long> x = l.get(i).stream().sorted().toList();
            System.out.printf("DATO  %s: %.0f transacciones/s, captura p50 %.1f ms, p99 %.1f ms, maxima %.1f ms%n", i == 0 ? "sin carga inicial" : "con carga inicial",
                    x.size() * 1000.0 / (hasta - desde), x.get(x.size() / 2) / 1000.0, x.get(x.size() * 99 / 100) / 1000.0, x.get(x.size() - 1) / 1000.0);
        }
    }

    private static boolean comparar(Map<String, Map<String, String>> verdad, Map<String, String> copia, Map<String, String> salida) {
        boolean bien = true;
        Map<String, Integer> sobran = new HashMap<>();
        for (String k : copia.keySet()) {
            String t = k.substring(0, k.indexOf('|', k.indexOf('|') + 1));
            if (verdad.containsKey(t) && !verdad.get(t).containsKey(k)) {
                sobran.merge(t, 1, Integer::sum);
            }
        }
        for (var t : verdad.entrySet()) {
            int faltan = 0;
            int distintas = 0;
            String muestra = "";
            for (var fila : t.getValue().entrySet()) {
                String c = copia.get(fila.getKey());
                if (c == null) {
                    faltan++;
                } else if (!canonica(Comun.leer(c)).equals(fila.getValue())) {
                    distintas++;
                    muestra = "\n      BD    " + recorte(fila.getValue()) + "\n      copia " + recorte(canonica(Comun.leer(c)));
                }
            }
            int s = sobran.getOrDefault(t.getKey(), 0);
            boolean ok = faltan + distintas + s == 0;
            bien &= ok;
            salida.put(t.getKey(), (ok ? "PASS" : "FAIL") + "  copia identica de " + t.getKey() + " (" + t.getValue().size() + " filas)"
                    + (ok ? "" : ": faltan " + faltan + ", sobran " + s + ", distintas " + distintas + muestra));
        }
        return bien;
    }

    private static String recorte(String s) {
        return s.length() > 600 ? s.substring(0, 600) : s;
    }

    private static String canonica(JsonNode d) {
        Map<String, String> m = new TreeMap<>();
        d.fields().forEachRemaining(x -> m.put(x.getKey(), x.getValue().isNull() ? null : x.getValue().isObject() ? x.getValue().toString() : x.getValue().asText()));
        return m.toString();
    }

    private static void leer(String[] f, Map<String, Map<String, String>> verdad) throws Exception {
        try (Connection c = DriverManager.getConnection(Comun.jdbc(f[1]), "postgres", ""); Statement s = c.createStatement(); Statement s2 = c.createStatement();
                ResultSet t = s.executeQuery("select schemaname||'.'||tablename, format('%I.%I',schemaname,tablename), attnames::text[] from pg_publication_tables where pubname='go_pub'")) {
            while (t.next()) {
                String[] cols = (String[]) t.getArray(3).getArray();
                List<String> pk = new ArrayList<>();
                try (ResultSet r = s2.executeQuery("select a.attname from pg_index i join pg_attribute a on a.attrelid=i.indrelid and a.attnum=any(i.indkey) where i.indisprimary and i.indrelid='"
                        + t.getString(2) + "'::regclass order by array_position(i.indkey::int2[], a.attnum)")) {
                    while (r.next()) {
                        pk.add(r.getString(1));
                    }
                }
                StringBuilder q = new StringBuilder("select ");
                for (String x : cols) { // la funcion de salida del tipo, por un camino distinto al del cargador
                    q.append(q.length() > 7 ? "," : "").append("case when \"").append(x).append("\" is not null then format('%s',\"").append(x).append("\") end");
                }
                Map<String, String> filas = new HashMap<>();
                try (ResultSet r = s2.executeQuery(q + " from " + t.getString(2))) {
                    while (r.next()) {
                        Map<String, String> m = new TreeMap<>();
                        for (int i = 0; i < cols.length; i++) {
                            m.put(cols[i], r.getString(i + 1));
                        }
                        var k = Comun.JSON.createArrayNode();
                        pk.forEach(x -> k.add(m.get(x)));
                        filas.put(f[0] + "|" + t.getString(1) + "|" + k, m.toString());
                    }
                }
                verdad.put(f[0] + "|" + t.getString(1), filas);
            }
        }
    }

    private static boolean historial() throws Exception {
        Path p = Path.of("/tmp/esperado");
        if (!Files.exists(p)) {
            return true;
        }
        Map<String, List<JsonNode>> vistos = new HashMap<>();
        for (String[] kv : Comun.leerTodo(Comun.AUDITORIA)) {
            JsonNode t = Comun.leer(kv[1]);
            if (!t.get("estado").asText().equals("CORRECCION")) {
                for (JsonNode c : t.get("cambios")) {
                    if (c.get("tb").asText().equals("tddl04")) {
                        vistos.computeIfAbsent(t.get("f").asText() + "|" + t.get("x").asText(), k -> new ArrayList<>()).add(c);
                    }
                }
            }
        }
        int total = 0;
        int perdidas = 0;
        int repetidas = 0;
        int mal = 0;
        String muestra = "";
        for (String l : Files.readAllLines(p)) {
            String[] x = l.split("\t", 4);
            total++;
            List<JsonNode> v = vistos.getOrDefault(x[0] + "|" + x[1], List.of());
            if (v.isEmpty()) {
                perdidas++;
                continue;
            }
            repetidas += v.size() > 1 ? 1 : 0;
            JsonNode c = v.get(0);
            JsonNode fila = EXACTO.readTree(x[3]);
            String pk = c.get("pk").path(0).asText();
            boolean ok = c.get("op").asText().equals(x[2]) && (x[2].equals("D")
                    ? Objects.equals(c.get("a").path(pk).asText(), fila.path(pk).asText("?")) : canonica(c.get("d")).equals(canonica(fila)));
            if (!ok) {
                mal++;
                muestra = "\n      BD     " + recorte(l) + "\n      evento " + recorte(c.toString());
            }
        }
        boolean bien = perdidas + repetidas + mal == 0 && total > 0;
        System.out.println((bien ? "PASS" : "FAIL") + "  historial de tddl04: " + total + " operaciones, perdidas " + perdidas + ", repetidas " + repetidas + ", mal interpretadas " + mal + muestra);
        return bien;
    }

    private Comparador() { }
}
