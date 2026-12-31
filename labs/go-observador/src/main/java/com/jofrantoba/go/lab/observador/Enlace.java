package com.jofrantoba.go.lab.observador;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPubSub;
import redis.clients.jedis.params.XAddParams;

/**
 * Enlace de un plano de datos con el de control. Recibe la configuracion (cache; si falla, PostgreSQL; si
 * ambos fallan, se conserva la ultima) y envia eventos. Nunca detiene la captura: trabaja en hilos propios.
 */
final class Enlace {
    private static final long REVISAR_MS = 5000;
    private final String grupo = Comun.PREFIJO;
    private final String yo = Comun.env("HOSTNAME", "local") + "-" + ProcessHandle.current().pid();
    private final Semaphore despertar = new Semaphore(0);
    private final BlockingQueue<String> salida = new ArrayBlockingQueue<>(1000);
    private final Boveda.Plano bd = new Boveda.Plano("openbao:database/creds/plano-datos");
    private volatile JsonNode doc;

    void iniciar() {
        Thread.ofPlatform().daemon().name("config").start(this::leer);
        Thread.ofPlatform().daemon().name("avisos").start(this::escuchar);
        Thread.ofPlatform().daemon().name("eventos").start(this::enviar);
    }

    /** Ultima configuracion conocida; null mientras no haya llegado ninguna. */
    JsonNode doc() {
        return doc;
    }

    void informar(String tipo, String fuente, long rev, String estado, String detalle) {
        ObjectNode o = Comun.JSON.createObjectNode().put("tipo", tipo).put("grupo", grupo).put("fuente", fuente).put("dp", yo)
                .put("rev", rev).put("estado", estado).put("detalle", detalle).put("hora", System.currentTimeMillis());
        salida.offer(o.toString()); // si se llena se pierde el aviso, no la captura: el siguiente latido lo corrige
    }

    private void leer() {
        while (true) {
            String s = null;
            String via = "cache";
            try (Jedis c = Plano.cache(1000)) {
                s = c.get(Plano.doc(grupo));
            } catch (RuntimeException e) {
                via = "PostgreSQL (" + e.getClass().getSimpleName() + ")";
            }
            try {
                if (s == null) {
                    via = via.equals("cache") ? "PostgreSQL (cache vacia)" : via;
                    s = respaldo();
                }
                JsonNode n = s == null ? null : Comun.leer(s);
                if (n != null && (doc == null || n.get("rev").asLong() > doc.get("rev").asLong())) {
                    Comun.log("CONFIGURACION revision " + n.get("rev") + " desde " + via);
                    doc = n;
                }
            } catch (Exception e) {
                Comun.log("SIN CONTROL: sigo con la ultima configuracion. " + e.getMessage());
            }
            try {
                despertar.tryAcquire(doc == null ? 500 : REVISAR_MS, TimeUnit.MILLISECONDS);
                despertar.drainPermits();
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private String respaldo() throws Exception {
        try (Connection c = bd.abrir();
                PreparedStatement p = c.prepareStatement("select doc::text from configuracion where grupo=?")) {
            p.setString(1, grupo);
            try (ResultSet r = p.executeQuery()) {
                return r.next() ? r.getString(1) : null;
            }
        }
    }

    private void escuchar() {
        while (true) {
            try (Jedis c = Plano.cache(0)) {
                c.subscribe(new JedisPubSub() {
                    @Override
                    public void onSubscribe(String canal, int n) {
                        despertar.release(); // pudo haber cambios mientras no escuchaba
                    }

                    @Override
                    public void onMessage(String canal, String m) {
                        despertar.release();
                    }
                }, Plano.aviso(grupo));
            } catch (RuntimeException e) {
                Lector.dormir(1000);
            }
        }
    }

    private void enviar() {
        while (true) {
            try (Jedis c = Plano.cache(1000)) {
                while (true) {
                    c.xadd(Plano.EVENTOS, Map.of("e", salida.take()), XAddParams.xAddParams().maxLen(100_000).approximateTrimming());
                }
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                Lector.dormir(1000);
            }
        }
    }
}
