package com.jofrantoba.go.lab.observador;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Traductor del sistema cerrado de ejemplo: los nombres cripticos no salen de aqui.
 * Un pago = movimiento tipo 07 + saldo actualizado + cuota cancelada, en la misma transaccion.
 */
final class Traductor {
    record Resultado(List<ObjectNode> pagos, String alerta) { }

    private static final Map<String, Set<String>> ESPERADO = Map.of(
            "public.tmov01", Set.of("id", "tipo", "ncre", "ncuo", "imp", "mon", "fec"),
            "public.tcta02", Set.of("ncta", "sal"),
            "public.tcro05", Set.of("ncre", "ncuo", "est"));

    private Traductor() { }

    static Resultado traducir(JsonNode tx) {
        List<JsonNode> pagos = new ArrayList<>();
        List<String> cuotas = new ArrayList<>();
        int saldos = 0;
        for (JsonNode c : tx.get("cambios")) {
            String tb = c.path("sc").asText() + "." + c.get("tb").asText();
            JsonNode d = c.get("d");
            if (d == null || d.isNull() || !ESPERADO.containsKey(tb)) {
                continue;
            }
            for (String col : ESPERADO.get(tb)) {
                if (!d.has(col)) { // el proveedor cambio la tabla: detenerse, no adivinar
                    return new Resultado(List.of(), "ESQUEMA_DESCONOCIDO");
                }
            }
            String op = c.get("op").asText();
            if (tb.equals("public.tmov01") && op.equals("I") && d.get("tipo").asText().equals("07")) {
                pagos.add(c);
            } else if (tb.equals("public.tcro05") && op.equals("U") && d.get("est").asText().equals("C")) {
                cuotas.add(d.get("ncre").asText() + "/" + d.get("ncuo").asText());
            } else if (tb.equals("public.tcta02") && op.equals("U")) {
                saldos++;
            }
        }
        List<ObjectNode> r = new ArrayList<>();
        for (JsonNode c : pagos) {
            JsonNode d = c.get("d");
            if (saldos == 0 || !cuotas.contains(d.get("ncre").asText() + "/" + d.get("ncuo").asText())) {
                return new Resultado(List.of(), "TRADUCCION_INCOMPLETA");
            }
            r.add(Comun.JSON.createObjectNode()
                    .put("evento", "PagoRegistrado").put("version", 1)
                    .put("id", tx.get("id").asText() + "|" + c.get("n").asInt())
                    .put("fuente", tx.get("f").asText()).put("posicion", tx.get("p").asLong())
                    .put("credito", d.get("ncre").asText()).put("cuota", d.get("ncuo").asInt())
                    .put("importe", d.get("imp").asText()).put("moneda", d.get("mon").asText())
                    .put("fecha", d.get("fec").asText()).put("movimiento", d.get("id").asText()));
        }
        return new Resultado(r, null);
    }
}
