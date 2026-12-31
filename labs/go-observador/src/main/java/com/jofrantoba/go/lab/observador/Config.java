package com.jofrantoba.go.lab.observador;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashSet;
import java.util.Set;

/** Configuracion efectiva de una fuente, ya combinada por el plano de control. Dos iguales no obligan a reiniciar nada. */
record Config(String fuente, String empresa, int particion, boolean activa, String host, int puerto, String base, String credencial,
        String slot, String publicacion, String encarnacion, Set<String> incluir, int lote, long loteMs, int ventana,
        long pausaUs, String compresion, boolean reenviar) {

    static Config de(JsonNode f) {
        JsonNode a = f.get("ajustes");
        Set<String> incluir = new HashSet<>();
        a.get("incluir").forEach(x -> incluir.add(x.asText()));
        return new Config(texto(f, "fuente"), texto(f, "empresa"), f.get("particion").asInt(), f.get("activa").asBoolean(),
                texto(f, "host"), f.get("puerto").asInt(), texto(f, "base"), texto(f, "credencial"), texto(f, "slot"),
                texto(f, "publicacion"), texto(f, "encarnacion"), Set.copyOf(incluir), a.get("lote").asInt(),
                a.get("lote_ms").asLong(), a.get("ventana").asInt(), a.get("pausa_us").asLong(), texto(a, "compresion"),
                a.get("reenviar").asBoolean());
    }

    private static String texto(JsonNode n, String k) {
        return n.required(k).asText();
    }

    String jdbc() {
        return "jdbc:postgresql://" + host + ":" + puerto + "/" + base;
    }
}
