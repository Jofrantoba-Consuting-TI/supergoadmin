package com.jofrantoba.go.lab.observador;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import org.apache.flink.api.common.state.MapStateDescriptor;
import org.apache.flink.api.common.state.ValueState;
import org.apache.flink.api.common.state.ValueStateDescriptor;
import org.apache.flink.api.java.tuple.Tuple3;
import org.apache.flink.streaming.api.functions.co.KeyedBroadcastProcessFunction;
import org.apache.flink.util.Collector;

/**
 * Mantiene el estado actual de cada fila uniendo lo leido por una carga con los cambios del log, lleguen en el
 * orden que lleguen. Regla unica: un cambio cuenta sobre una lectura solo si no era visible en su snapshot.
 */
final class Copiar extends KeyedBroadcastProcessFunction<String, String, String, Tuple3<String, String, String>> {
    static final MapStateDescriptor<String, String> VACIADAS = new MapStateDescriptor<>("vaciadas", String.class, String.class);
    private static final ValueStateDescriptor<String> FILA = new ValueStateDescriptor<>("fila", String.class);
    private static final long OLVIDO = 3_600_000;

    /** Convierte los cambios de una transaccion en elementos por fila. Cambiar la clave es quitar una fila y poner otra. */
    static void separar(String s, Collector<String> out) {
        JsonNode t = Comun.leer(s);
        for (JsonNode c : t.get("cambios")) {
            JsonNode pk = c.path("pk");
            if (c.get("op").asText().equals("T") || pk.isEmpty()) {
                continue;
            }
            String nueva = c.get("d").isNull() ? null : clave(pk, c.get("d"));
            String vieja = c.get("a").isNull() ? null : clave(pk, c.get("a"));
            if (vieja != null && !vieja.equals(nueva)) {
                out.collect(elemento(t, c, vieja, Comun.JSON.nullNode()));
            }
            if (nueva != null) {
                out.collect(elemento(t, c, nueva, c.get("d")));
            }
        }
    }

    static void vaciados(String s, Collector<String> out) {
        if (!s.contains("\"op\":\"T\"")) {
            return;
        }
        JsonNode t = Comun.leer(s);
        for (JsonNode c : t.get("cambios")) {
            if (c.get("op").asText().equals("T")) {
                for (String tb : c.get("tb").asText().split(",")) {
                    out.collect(Comun.JSON.createObjectNode().put("t", "T").put("f", t.get("f").asText()).put("tb", tb).put("x", t.get("x").asLong())
                            .put("p", t.get("p").asLong()).put("n", c.get("n").asInt()).toString());
                }
            }
        }
    }

    private static String elemento(JsonNode t, JsonNode c, String k, JsonNode d) {
        ObjectNode o = Comun.JSON.createObjectNode().put("t", "C").put("f", t.get("f").asText()).put("tb", c.get("sc").asText() + "." + c.get("tb").asText())
                .put("k", k).put("x", t.get("x").asLong()).put("p", t.get("p").asLong()).put("n", c.get("n").asInt());
        o.set("d", d);
        return o.toString();
    }

    private static String clave(JsonNode pk, JsonNode fila) {
        ArrayNode k = Comun.JSON.createArrayNode();
        pk.forEach(c -> k.add(fila.path(c.asText()).asText()));
        return k.toString();
    }

    static String deFila(String s) {
        JsonNode j = Comun.leer(s);
        return j.get("f").asText() + "|" + j.get("tb").asText() + "|" + j.get("k").asText();
    }

    @Override
    public void processElement(String s, ReadOnlyContext ctx, Collector<Tuple3<String, String, String>> out) throws Exception {
        JsonNode e = Comun.leer(s);
        ValueState<String> estado = getRuntimeContext().getState(FILA);
        ObjectNode antes = estado.value() == null ? null : (ObjectNode) Comun.leer(estado.value());
        String v = ctx.getBroadcastState(VACIADAS).get(e.get("f").asText() + "|" + e.get("tb").asText());
        ObjectNode ahora = unir(antes, e, v == null ? null : Comun.leer(v));
        if (ahora != null) {
            estado.update(ahora.toString());
            publicar(ctx.getCurrentKey(), antes, ahora, out);
            if (ahora.get("d").isNull()) {
                ctx.timerService().registerProcessingTimeTimer(ctx.timerService().currentProcessingTime() + OLVIDO);
            }
        }
    }

    /**
     * Nuevo estado de la fila, o null si el elemento no aporta nada. Estado: d fila; p,n,x ultimo cambio; s,g ultima
     * lectura; v de que cambio salio cada valor que el ultimo cambio no trajo (el log no repite los grandes sin cambios).
     */
    static ObjectNode unir(ObjectNode antes, JsonNode e, JsonNode vaciada) {
        boolean hayCambio = antes != null && antes.has("p");
        if (e.get("t").asText().equals("C")) {
            if (vaciada != null && !despues(e, vaciada) || antes != null && antes.has("s") && Visible.en(e.get("x").asLong(), antes.get("s").asText())) {
                return null;
            }
            if (hayCambio && !despues(e, antes)) {
                return atrasado(antes, e);
            }
            ObjectNode r = antes == null ? Comun.JSON.createObjectNode() : antes.deepCopy();
            r.remove("v");
            r.set("d", e.get("d").deepCopy());
            for (String c : ausentes(e.get("d"))) {
                if (antes != null && antes.get("d").has(c) && !antes.get("d").get(c).isObject()) {
                    ((ObjectNode) r.get("d")).set(c, antes.get("d").get(c));
                    r.withObject("/v").set(c, origen(antes, c));
                } else {
                    r.withObject("/v").set(c, NADA);
                }
            }
            r.set("p", e.get("p"));
            r.set("n", e.get("n"));
            r.set("x", e.get("x"));
            return r;
        }
        String s = e.get("s").asText();
        if (vaciada != null && !Visible.en(vaciada.get("x").asLong(), s)
                || antes != null && antes.path("g").asLong(-1) > e.get("g").asLong()) {
            return null; // la tabla se vacio despues de esta lectura, o ya hay una carga posterior
        }
        ObjectNode r = antes == null ? Comun.JSON.createObjectNode() : antes.deepCopy();
        r.put("s", s);
        r.set("g", e.get("g"));
        if (!hayCambio || Visible.en(antes.get("x").asLong(), s)) {
            r.set("d", e.get("d"));
            r.remove("v");
        } else if (!antes.get("d").isNull() && antes.has("v")) {
            antes.get("v").fieldNames().forEachRemaining(c -> {
                JsonNode o = antes.get("v").get(c);
                if (e.get("d").has(c) && (o.get("p").asLong() == 0 || Visible.en(o.get("x").asLong(), s))) {
                    ((ObjectNode) r.get("d")).set(c, e.get("d").get(c));
                    ((ObjectNode) r.get("v")).set(c, NADA);
                }
            });
        }
        return r;
    }

    private static final ObjectNode NADA = Comun.JSON.createObjectNode().put("p", 0).put("n", 0).put("x", 0);

    private static JsonNode origen(JsonNode estado, String c) {
        if (estado.path("v").has(c)) {
            return estado.get("v").get(c);
        }
        return estado.has("p") ? Comun.JSON.createObjectNode().<ObjectNode>set("p", estado.get("p")).<ObjectNode>set("n", estado.get("n")).set("x", estado.get("x")) : NADA;
    }

    /** Un cambio anterior al ultimo solo puede aportar los valores que el ultimo no trajo. */
    private static ObjectNode atrasado(ObjectNode antes, JsonNode e) {
        if (!antes.has("v") || antes.get("d").isNull() || e.get("d").isNull()) {
            return null;
        }
        ObjectNode r = antes.deepCopy();
        boolean aporta = false;
        for (var i = antes.get("v").fieldNames(); i.hasNext(); ) {
            String c = i.next();
            if (e.get("d").has(c) && !e.get("d").get(c).isObject() && despues(e, antes.get("v").get(c))) {
                ((ObjectNode) r.get("d")).set(c, e.get("d").get(c));
                ((ObjectNode) r.get("v")).set(c, Comun.JSON.createObjectNode().<ObjectNode>set("p", e.get("p")).<ObjectNode>set("n", e.get("n")).set("x", e.get("x")));
                aporta = true;
            }
        }
        return aporta ? r : null;
    }

    private static List<String> ausentes(JsonNode d) {
        List<String> l = new ArrayList<>();
        d.fieldNames().forEachRemaining(c -> {
            if (d.get(c).isObject()) {
                l.add(c);
            }
        });
        return l;
    }

    /** Si cambia la clave y un valor grande no, el log no dice cuanto vale para la clave nueva: hay que releer la tabla. */
    static void incompletas(String s, Collector<Tuple3<String, String, String>> out) {
        if (!s.contains("\"sinCambios\":true")) {
            return;
        }
        JsonNode t = Comun.leer(s);
        for (JsonNode c : t.get("cambios")) {
            JsonNode pk = c.path("pk");
            if (c.get("op").asText().equals("U") && !pk.isEmpty() && !c.get("a").isNull() && !clave(pk, c.get("a")).equals(clave(pk, c.get("d"))) && !ausentes(c.get("d")).isEmpty()) {
                ObjectNode o = Comun.JSON.createObjectNode().put("t", "E").put("f", t.get("f").asText()).put("tb", c.get("sc").asText() + "." + c.get("tb").asText())
                        .put("es", "incompleta").put("p", t.get("p").asLong());
                ausentes(c.get("d")).forEach(o.withObject("/dif").withArray("incompleta")::add);
                out.collect(Tuple3.of(Comun.AVISOS, t.get("f").asText(), o.toString()));
            }
        }
    }

    private static boolean despues(JsonNode a, JsonNode b) {
        long d = a.get("p").asLong() - b.get("p").asLong();
        return d > 0 || d == 0 && a.get("n").asInt() > b.get("n").asInt();
    }

    private static void publicar(String clave, JsonNode antes, JsonNode ahora, Collector<Tuple3<String, String, String>> out) {
        JsonNode d = ahora.get("d");
        if (antes == null ? !d.isNull() : !d.equals(antes.get("d"))) {
            out.collect(Tuple3.of(Comun.COPIA, clave, d.isNull() ? "" : d.toString())); // vacio = borrar la clave
        }
    }

    @Override
    public void processBroadcastElement(String s, Context ctx, Collector<Tuple3<String, String, String>> out) throws Exception {
        JsonNode e = Comun.leer(s);
        String t = e.get("t").asText();
        if (t.equals("E")) {
            return;
        }
        String tabla = e.get("f").asText() + "|" + e.get("tb").asText();
        if (t.equals("T")) {
            String v = ctx.getBroadcastState(VACIADAS).get(tabla);
            if (v != null && !despues(e, Comun.leer(v))) {
                return;
            }
            ctx.getBroadcastState(VACIADAS).put(tabla, s);
        }
        ctx.applyToKeyedState(FILA, (clave, estado) -> {
            if (!clave.startsWith(tabla + "|") || estado.value() == null) {
                return;
            }
            ObjectNode f = (ObjectNode) Comun.leer(estado.value());
            if (!f.get("d").isNull() && sobra(f, e)) {
                f.putNull("d");
                estado.update(f.toString());
                out.collect(Tuple3.of(Comun.COPIA, clave, ""));
            }
        });
    }

    /** T: la fila es anterior al vaciado. K: la carga termino y no la encontro, asi que ya no existe en la BD. */
    static boolean sobra(JsonNode f, JsonNode e) {
        if (e.get("t").asText().equals("T")) {
            return !(f.has("p") && despues(f, e)) && !(f.has("s") && Visible.en(e.get("x").asLong(), f.get("s").asText()));
        }
        return f.path("g").asLong(-1) < e.get("g").asLong() && (!f.has("x") || Visible.en(f.get("x").asLong(), e.get("s").asText()));
    }

    @Override
    public void onTimer(long ts, OnTimerContext ctx, Collector<Tuple3<String, String, String>> out) throws Exception {
        ValueState<String> estado = getRuntimeContext().getState(FILA);
        if (estado.value() != null && Comun.leer(estado.value()).get("d").isNull()) {
            estado.clear();
        }
    }
}
