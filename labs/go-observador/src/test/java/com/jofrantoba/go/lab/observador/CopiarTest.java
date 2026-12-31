package com.jofrantoba.go.lab.observador;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class CopiarTest {
    @Test
    void visibilidad_con_transacciones_abiertas_y_vuelta_del_contador() {
        assertTrue(Visible.en(9, "10:20:12,15"));
        assertFalse(Visible.en(12, "10:20:12,15"));
        assertTrue(Visible.en(13, "10:20:12,15"));
        assertFalse(Visible.en(20, "10:20:"));
        assertTrue(Visible.en(4294967290L, "4294967300:4294967300:")); // el contador de 32 bits ya dio la vuelta
        assertFalse(Visible.en(5, "4294967300:4294967300:"));
        assertTrue(Visible.en(3, "4294967300:4294967300:"));
    }

    /** Historias al azar entregadas en desorden: la copia siempre termina igual a la tabla. */
    @Test
    void converge_en_cualquier_orden_de_llegada() {
        for (int semilla = 0; semilla < 20_000; semilla++) {
            una(new Random(semilla), semilla);
        }
    }

    private record Tx(long x, Map<Integer, String[]> cambios) { }

    private void una(Random r, int semilla) {
        Map<Integer, String[]> tabla = new TreeMap<>(); // clave -> chico, grande
        List<Tx> abiertas = new ArrayList<>();
        List<JsonNode> cambios = new ArrayList<>();
        List<List<JsonNode>> cargas = new ArrayList<>();
        List<JsonNode> finales = new ArrayList<>();
        List<JsonNode> vaciados = new ArrayList<>();
        long x = 100;
        long p = 1000;
        int cursor = -1;
        for (int i = 0; i < 40; i++) {
            int que = r.nextInt(20);
            if (que < 7 && abiertas.size() < 3) {
                abiertas.add(new Tx(x++, new HashMap<>()));
            } else if (que < 14 && !abiertas.isEmpty()) { // se confirman en un orden distinto al de sus numeros
                Tx t = abiertas.remove(r.nextInt(abiertas.size()));
                p += 10;
                for (int n = 0; n < 1 + r.nextInt(3); n++) {
                    int k = r.nextInt(5);
                    String[] v = tabla.get(k);
                    ObjectNode e = Comun.JSON.createObjectNode().put("t", "C").put("k", k).put("x", t.x).put("p", p).put("n", n);
                    if (v != null && r.nextInt(3) == 0) {
                        tabla.remove(k);
                        e.putNull("d");
                    } else {
                        boolean grande = v == null || r.nextInt(3) == 0;
                        v = new String[] {"c" + p + n, grande ? "g" + p + n : v[1]};
                        tabla.put(k, v);
                        ObjectNode d = e.putObject("d").put("c", v[0]);
                        if (grande) {
                            d.put("g", v[1]);
                        } else {
                            d.putObject("g").put("sinCambios", true);
                        }
                    }
                    cambios.add(e);
                }
            } else if (que == 14) {
                p += 10;
                tabla.clear();
                vaciados.add(Comun.JSON.createObjectNode().put("t", "T").put("x", x++).put("p", p).put("n", 0));
            } else if (que > 14) {
                var ids = new TreeSet<>(abiertas.stream().map(Tx::x).toList());
                String s = (ids.isEmpty() ? x : ids.first()) + ":" + x + ":" + ids.stream().map(String::valueOf).collect(Collectors.joining(","));
                if (cursor < 0) {
                    cargas.add(new ArrayList<>());
                    finales.add(Comun.JSON.createObjectNode().put("t", "K").put("g", cargas.size()).put("s", s));
                    cursor = 0;
                }
                int hasta = cursor + 2;
                for (var f : tabla.entrySet()) {
                    if (f.getKey() >= cursor && f.getKey() < hasta) {
                        ObjectNode e = Comun.JSON.createObjectNode().put("t", "R").put("k", f.getKey()).put("g", cargas.size()).put("s", s);
                        e.putObject("d").put("c", f.getValue()[0]).put("g", f.getValue()[1]);
                        cargas.get(cargas.size() - 1).add(e);
                    }
                }
                cursor = hasta > 4 ? -1 : hasta;
            }
        }
        if (cursor >= 0) {
            finales.remove(finales.size() - 1); // carga sin terminar: no se avisa su fin
        }
        // Cada canal conserva su propio orden solo donde Flink lo garantiza; los cambios llegan revueltos.
        Collections.shuffle(cambios, r);
        List<JsonNode> lecturas = new ArrayList<>();
        for (int g = 0; g < cargas.size(); g++) {
            Collections.shuffle(cargas.get(g), r);
            lecturas.addAll(cargas.get(g));
            if (g < finales.size()) {
                lecturas.add(finales.get(g));
            }
        }
        List<List<JsonNode>> canales = new ArrayList<>(List.of(cambios, lecturas, vaciados));
        Map<Integer, ObjectNode> estado = new HashMap<>();
        JsonNode vaciada = null;
        while (canales.stream().anyMatch(c -> !c.isEmpty())) {
            List<JsonNode> canal = canales.get(r.nextInt(3));
            if (canal.isEmpty()) {
                continue;
            }
            JsonNode e = canal.remove(0);
            if (e.has("k")) {
                int k = e.get("k").asInt();
                ObjectNode n = Copiar.unir(estado.get(k), e, vaciada);
                if (n != null) {
                    estado.put(k, n);
                }
            } else {
                vaciada = e.get("t").asText().equals("T") ? e : vaciada;
                for (ObjectNode f : estado.values()) {
                    if (!f.get("d").isNull() && Copiar.sobra(f, e)) {
                        f.putNull("d");
                    }
                }
            }
        }
        // Una fila cuyo historial empezo antes de la prueba no existe aqui: la tabla parte vacia y todo es comparable.
        Map<Integer, String> copia = new TreeMap<>();
        estado.forEach((k, f) -> {
            if (!f.get("d").isNull()) {
                copia.put(k, f.get("d").toString());
            }
        });
        Map<Integer, String> real = new TreeMap<>();
        tabla.forEach((k, v) -> real.put(k, Comun.JSON.createObjectNode().put("c", v[0]).put("g", v[1]).toString()));
        assertEquals(real, copia, "semilla " + semilla);
    }
}
