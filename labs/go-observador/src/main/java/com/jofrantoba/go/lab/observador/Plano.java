package com.jofrantoba.go.lab.observador;

import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.Jedis;

/** Lo que comparten el plano de control y los planos de datos: nombres en cache y conexiones. */
final class Plano {
    /** Avisos de los planos de datos al de control. Tamaño acotado: si nadie los lee, no llenan la cache. */
    static final String EVENTOS = "cdc:eventos";
    static final String BD = "jdbc:postgresql://" + Comun.env("PLANO_BD", "pg-control:5432/plano") + "?connectTimeout=2&socketTimeout=5&tcpKeepAlive=true";

    private Plano() { }

    static String doc(String grupo) {
        return "cdc:{" + grupo + "}:cfg";
    }

    static String rev(String grupo) {
        return "cdc:{" + grupo + "}:rev";
    }

    static String aviso(String grupo) {
        return "cdc:{" + grupo + "}:cambio";
    }

    /** @param esperaMs 0 = sin limite, para suscribirse */
    static Jedis cache(int esperaMs) {
        return new Jedis(HostAndPort.from(Comun.env("CACHE", "cache:6379")), DefaultJedisClientConfig.builder()
                .connectionTimeoutMillis(1000).socketTimeoutMillis(esperaMs).build());
    }
}
