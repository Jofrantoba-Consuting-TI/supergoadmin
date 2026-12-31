package com.jofrantoba.go.lab.observador;

import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.postgresql.PGConnection;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.StreamEntryID;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.params.XAutoClaimParams;
import redis.clients.jedis.params.XReadGroupParams;
import redis.clients.jedis.resps.StreamEntry;

/**
 * Plano de control. PostgreSQL es la verdad; aqui no se guarda nada, por eso puede haber varias replicas:
 * todas publican y la cache solo acepta una revision mayor. No toca los datos capturados: si se detiene,
 * los planos de datos siguen leyendo.
 */
public final class PlanoControl {
    private static final String PUBLICAR = "if tonumber(redis.call('GET',KEYS[1]) or '0') >= tonumber(ARGV[1]) then return 0 end "
            + "redis.call('SET',KEYS[2],ARGV[2]) redis.call('SET',KEYS[1],ARGV[1]) redis.call('PUBLISH',KEYS[3],ARGV[1]) return 1";
    private static final String GRUPO = "plano-control";

    private static final Boveda.Plano BD = new Boveda.Plano("openbao:database/creds/plano-control");

    private interface Tarea {
        void ejecutar() throws Exception;
    }

    public static void main(String[] a) {
        Thread.ofPlatform().name("eventos").start(() -> siempre("eventos", PlanoControl::recibir));
        siempre("configuracion", PlanoControl::publicar);
    }

    private static void siempre(String que, Tarea t) {
        while (true) {
            try {
                t.ejecutar();
                continue;
            } catch (Exception e) {
                Comun.log("REINTENTO " + que + ": " + e.getClass().getSimpleName() + " " + e.getMessage());
            }
            Lector.dormir(1000);
        }
    }

    /** Lleva a cache cada revision nueva. Compara siempre con lo que la cache tiene: si se vacio, la rellena. */
    private static void publicar() throws Exception {
        try (Connection c = BD.abrir(); Statement st = c.createStatement();
                Jedis cache = Plano.cache(2000)) {
            st.execute("listen plano");
            while (!BD.vencida()) { // al vencer se reabre con otra credencial
                List<String[]> docs = new ArrayList<>();
                try (ResultSet r = st.executeQuery("select g.nombre, r.n from grupo g, revision r")) {
                    while (r.next()) {
                        String en = cache.get(Plano.rev(r.getString(1)));
                        if (en == null || Long.parseLong(en) < r.getLong(2)) {
                            docs.add(new String[] {r.getString(1)});
                        }
                    }
                }
                for (String[] d : docs) {
                    try (PreparedStatement ps = c.prepareStatement("select rev, doc::text from configuracion where grupo=?")) {
                        ps.setString(1, d[0]);
                        try (ResultSet r = ps.executeQuery()) {
                            if (r.next() && Long.valueOf(1).equals(cache.eval(PUBLICAR,
                                    List.of(Plano.rev(d[0]), Plano.doc(d[0]), Plano.aviso(d[0])), List.of(r.getString(1), r.getString(2))))) {
                                Comun.log("PUBLICADA " + d[0] + " revision " + r.getString(1));
                            }
                        }
                    }
                }
                c.unwrap(PGConnection.class).getNotifications(1000);
            }
        }
    }

    /** Cada evento lo procesa una sola replica y se confirma despues de guardarlo; repetirlo no cambia nada. */
    private static void recibir() throws Exception {
        String yo = Comun.env("HOSTNAME", "local");
        try (Connection c = BD.abrir(); Jedis cache = Plano.cache(5000)) {
            c.setAutoCommit(false);
            try {
                cache.xgroupCreate(Plano.EVENTOS, GRUPO, new StreamEntryID(0, 0), true);
            } catch (JedisDataException e) {
                if (!e.getMessage().startsWith("BUSYGROUP")) {
                    throw e;
                }
            }
            while (!BD.vencida()) {
                guardar(c, cache, cache.xautoclaim(Plano.EVENTOS, GRUPO, yo, 10_000, new StreamEntryID(0, 0), XAutoClaimParams.xAutoClaimParams().count(200)).getValue());
                var r = cache.xreadGroup(GRUPO, yo, XReadGroupParams.xReadGroupParams().count(200).block(1000),
                        Map.of(Plano.EVENTOS, StreamEntryID.UNRECEIVED_ENTRY));
                if (r != null) {
                    for (var x : r) {
                        guardar(c, cache, x.getValue());
                    }
                }
            }
        }
    }

    private static void guardar(Connection c, Jedis cache, List<StreamEntry> es) throws Exception {
        if (es.isEmpty()) {
            return;
        }
        try (PreparedStatement est = c.prepareStatement("insert into estado values (?,?,?,?,?,?,to_timestamp(?::numeric/1000)) on conflict (grupo,fuente) do update set"
                        + " plano_datos=excluded.plano_datos, rev=excluded.rev, estado=excluded.estado, detalle=excluded.detalle, hora=excluded.hora where estado.hora <= excluded.hora");
                PreparedStatement ev = c.prepareStatement("insert into evento values (?,?,?,?,?,?,?,to_timestamp(?::numeric/1000)) on conflict do nothing")) {
            for (StreamEntry e : es) {
                if (e.getFields() == null) {
                    continue; // recortado del stream antes de leerse
                }
                JsonNode j = Comun.leer(e.getFields().get("e"));
                String[] v = {j.get("grupo").asText(), j.get("fuente").asText(), j.get("dp").asText(), j.get("rev").asText(),
                        j.get("estado").asText(), j.path("detalle").asText(null), j.get("hora").asText()};
                poner(est, v, -1);
                est.executeUpdate();
                if (!j.get("tipo").asText().equals("LATIDO")) {
                    String[] w = {e.getID().toString(), v[0], v[1], v[2], j.get("tipo").asText(), v[3], v[5], v[6]};
                    poner(ev, w, 5);
                    ev.executeUpdate();
                }
            }
        }
        c.commit();
        cache.xack(Plano.EVENTOS, GRUPO, es.stream().map(StreamEntry::getID).toArray(StreamEntryID[]::new));
    }

    private static void poner(PreparedStatement p, String[] v, int rev) throws Exception {
        int r = rev < 0 ? 3 : rev;
        for (int i = 0; i < v.length; i++) {
            if (i == r) {
                p.setLong(i + 1, Long.parseLong(v[i]));
            } else {
                p.setString(i + 1, v[i]);
            }
        }
    }

    private PlanoControl() { }
}
