package com.jofrantoba.go.lab.observador;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Compara lo que dice la BD (la verdad) con lo que salio de Flink. La BD no participa en el flujo,
 * asi que un error del observador no puede ocultarse aqui.
 */
public final class Verificador {
    private static int malas;

    public static void main(String[] a) throws Exception {
        long limite = System.currentTimeMillis() + 1000L * Integer.parseInt(Comun.env("ESPERA", "100"));
        Map<String, Map<String, String[]>> verdad = new HashMap<>();
        for (String[] f : Comun.fuentes()) {
            verdad.put(f[0], filas(f[1]));
        }
        int esperado = verdad.values().stream().mapToInt(Map::size).sum();
        while (true) {
            long[] mov = {0};
            Comun.recorrer(Comun.AUDITORIA, x -> {
                JsonNode t = Comun.leer(x[1]);
                mov[0] += t.get("estado").asText().equals("CORRECCION") ? 0 : movimientos(t);
            });
            if (mov[0] >= esperado || System.currentTimeMillis() > limite) {
                break;
            }
            Thread.sleep(1000);
        }
        Thread.sleep(4000); // un duplicado tardio debe tener ocasion de aparecer
        List<JsonNode> aud = new ArrayList<>();
        Comun.recorrer(Comun.AUDITORIA, x -> aud.add(Comun.leer(x[1])));

        Set<String> crudos = new HashSet<>();
        int[] repetidos = {0};
        Comun.recorrer(Comun.CRUDO, kv -> {
            JsonNode j = Comun.leer(kv[1]);
            if (j.get("t").asText().equals("C") && !crudos.add(kv[0] + "|" + j.get("n").asInt())) {
                repetidos[0]++;
            }
        });
        System.out.println("DATO  filas en la BD=" + esperado + "  cambios crudos distintos=" + crudos.size() + "  repetidos en crudo=" + repetidos[0]);

        Map<String, String> usuario = new HashMap<>();
        Map<String, Integer> estados = new TreeMap<>();
        for (JsonNode t : aud) {
            estados.merge(t.get("estado").asText(), 1, Integer::sum);
            if (t.has("usuario")) {
                usuario.put(t.get("id").asText(), t.get("usuario").asText());
            }
        }
        System.out.println("DATO  estados=" + estados);
        Map<String, Integer> vistos = new HashMap<>();
        int ajenos = 0;
        int sinAtribuir = 0;
        int directoMal = 0;
        int directos = 0;
        int incompletos = 0;
        int homonimos = 0;
        for (JsonNode t : aud) {
            if (t.get("estado").asText().equals("CORRECCION")) {
                continue;
            }
            for (JsonNode c : t.get("cambios")) {
                if (c.get("op").asText().equals("T")) {
                    continue; // vaciar tablas no tiene filas ni clave
                }
                incompletos += t.path("bd").asText().equals("banco") && t.path("motor").asText().equals("postgresql") && t.has("ts") && t.has("tc")
                        && c.path("pk").size() > 0 && c.path("l").asLong() > 0 ? 0 : 1;
                homonimos += c.path("sc").asText().equals("legado") ? 1 : 0;
                if (!esMovimiento(c)) {
                    continue;
                }
                vistos.merge(t.get("f").asText() + "|" + c.get("d").get("id").asText(), 1, Integer::sum);
                String real = c.get("d").get("ref").asText().split("\\|")[0];
                String dicho = usuario.get(t.get("id").asText());
                if (real.equals("DIRECTO")) {
                    directos++;
                    directoMal += dicho == null ? 0 : 1;
                } else if (dicho == null) {
                    sinAtribuir++;
                } else if (!dicho.equals(real)) {
                    ajenos++;
                }
            }
        }
        int faltan = 0;
        for (var f : verdad.entrySet()) {
            for (String id : f.getValue().keySet()) {
                faltan += vistos.containsKey(f.getKey() + "|" + id) ? 0 : 1;
            }
        }
        comprobar("cero operaciones perdidas", faltan == 0, faltan);
        long dobles = vistos.values().stream().filter(n -> n > 1).count();
        comprobar("cero operaciones duplicadas", dobles == 0, dobles);
        comprobar("nada inventado", vistos.size() + faltan == esperado, vistos.size());
        comprobar("cero atribuidas a otra persona", ajenos == 0, ajenos);
        comprobar("cero de GO sin atribuir", sinAtribuir == 0, sinAtribuir);
        comprobar("accesos directos detectados (" + directos + ")", directoMal == 0 && directos > 0, directoMal);
        comprobar("todo cambio trae base, motor, horas, posicion y clave primaria", incompletos == 0, incompletos);
        int enLegado = 0;
        for (String[] f : Comun.fuentes()) {
            enLegado += contar(f[1], "select count(*) from legado.tmov01");
        }
        comprobar("tabla homonima de otro esquema no se confunde (" + enLegado + ")", homonimos == enLegado && enLegado > 0, homonimos);
        saldos(aud);

        Map<String, Integer> pagos = new HashMap<>();
        Comun.leerTodo(Comun.PAGOS).stream().map(x -> Comun.leer(x[1]))
                .forEach(p -> pagos.merge(p.get("fuente").asText() + "|" + p.get("movimiento").asText(), 1, Integer::sum));
        Set<String> debidos = new HashSet<>();
        verdad.forEach((f, m) -> m.forEach((id, v) -> {
            if (v[0].equals("07")) {
                debidos.add(f + "|" + id);
            }
        }));
        comprobar("un PagoRegistrado por pago (" + debidos.size() + ")",
                pagos.keySet().equals(debidos) && pagos.values().stream().allMatch(n -> n == 1), pagos.size());

        Map<String, Integer> alertas = new TreeMap<>();
        Comun.leerTodo(Comun.ALERTAS).forEach(x -> alertas.merge(Comun.leer(x[1]).get("alerta").asText(), 1, Integer::sum));
        System.out.println("DATO  alertas=" + alertas);
        comprobar("sin cadena rota ni transacciones incompletas", !alertas.containsKey("CADENA_ROTA")
                && !alertas.containsKey("INCOMPLETA") && !alertas.containsKey("REENVIO_SIN_ORIGINAL"), alertas.size());
        System.out.println(malas == 0 ? "RESULTADO PASS" : "RESULTADO FAIL (" + malas + ")");
        System.exit(malas == 0 ? 0 : 1);
    }

    /** Cada valor "antes" debe ser el "despues" del cambio previo: prueba independiente de orden y ausencia de saltos. */
    private static void saldos(List<JsonNode> aud) throws Exception {
        Map<String, List<Object[]>> porCuenta = new HashMap<>();
        for (JsonNode t : aud) {
            if (t.get("estado").asText().equals("CORRECCION")) {
                continue;
            }
            for (JsonNode c : t.get("cambios")) {
                if (c.get("tb").asText().equals("tcta02") && c.get("op").asText().equals("U")) {
                    porCuenta.computeIfAbsent(t.get("f").asText() + "|" + c.get("d").get("ncta").asText(), k -> new ArrayList<>())
                            .add(new Object[] {t.get("p").asLong(), c.get("n").asInt(), c.get("a").get("sal").asText(), c.get("d").get("sal").asText()});
                }
            }
        }
        int saltos = 0;
        int distintos = 0;
        for (String[] f : Comun.fuentes()) {
            try (Connection c = DriverManager.getConnection(Comun.jdbc(f[1]), "postgres", "");
                    ResultSet r = c.createStatement().executeQuery("select ncta, sal from tcta02")) {
                while (r.next()) {
                    List<Object[]> l = porCuenta.getOrDefault(f[0] + "|" + r.getString(1), List.of());
                    l = new ArrayList<>(l);
                    l.sort(Comparator.<Object[]>comparingLong(x -> (Long) x[0]).thenComparingInt(x -> (Integer) x[1]));
                    BigDecimal s = new BigDecimal("1000000");
                    for (Object[] x : l) {
                        saltos += new BigDecimal((String) x[2]).compareTo(s) == 0 ? 0 : 1;
                        s = new BigDecimal((String) x[3]);
                    }
                    distintos += s.compareTo(r.getBigDecimal(2)) == 0 ? 0 : 1;
                }
            }
        }
        comprobar("valor anterior enlaza con el previo", saltos == 0, saltos);
        comprobar("saldo reconstruido igual al de la BD", distintos == 0, distintos);
    }

    private static long movimientos(JsonNode t) {
        long n = 0;
        for (JsonNode c : t.get("cambios")) {
            n += esMovimiento(c) ? 1 : 0;
        }
        return n;
    }

    private static boolean esMovimiento(JsonNode c) {
        return c.path("sc").asText().equals("public") && c.get("tb").asText().equals("tmov01") && c.get("op").asText().equals("I");
    }

    private static int contar(String host, String sql) throws Exception {
        try (Connection c = DriverManager.getConnection(Comun.jdbc(host), "postgres", ""); ResultSet r = c.createStatement().executeQuery(sql)) {
            r.next();
            return r.getInt(1);
        }
    }

    private static Map<String, String[]> filas(String host) throws Exception {
        Map<String, String[]> m = new HashMap<>();
        try (Connection c = DriverManager.getConnection(Comun.jdbc(host), "postgres", "");
                ResultSet r = c.createStatement().executeQuery("select id::text, tipo, ref from tmov01")) {
            while (r.next()) {
                m.put(r.getString(1), new String[] {r.getString(2), r.getString(3)});
            }
        }
        return m;
    }

    private static void comprobar(String que, boolean ok, long dato) {
        malas += ok ? 0 : 1;
        System.out.println((ok ? "PASS  " : "FAIL  ") + que + (ok ? "" : " -> " + dato));
    }

    private Verificador() { }
}
