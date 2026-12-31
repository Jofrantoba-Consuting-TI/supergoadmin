package com.jofrantoba.go.lab.observador;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;

/**
 * Lo que GO agregaria a la conexion que ya entrega envuelta. El hilo de la aplicacion solo deja el
 * evento en una cola limitada; si esta llena se descarta y se cuenta, nunca espera.
 */
final class CapturaGo implements AutoCloseable {
    /** Como se obtiene el numero de transaccion que tambien aparece en el log del motor. */
    enum Modo { NINGUNO, PREGUNTA, JUNTO }

    private record Evento(String fuente, long xid, String usuario, String empresa, List<String> sql, long ts) { }

    private final ArrayBlockingQueue<Evento> cola = new ArrayBlockingQueue<>(50_000);
    private final AtomicLong perdidos = new AtomicLong();
    private final KafkaProducer<String, String> prod;
    private final Thread hilo;
    private volatile boolean activo = true;

    CapturaGo() {
        Properties p = new Properties();
        p.put("bootstrap.servers", Comun.KAFKA);
        p.put("key.serializer", StringSerializer.class.getName());
        p.put("value.serializer", StringSerializer.class.getName());
        p.put("linger.ms", "20");
        p.put("compression.type", "lz4");
        prod = new KafkaProducer<>(p);
        hilo = new Thread(this::enviar, "go-captura");
        hilo.setDaemon(true);
        hilo.start();
    }

    Connection envolver(Connection real, String fuente, String usuario, String empresa, Modo modo) throws SQLException {
        return envolver(real, fuente, usuario, empresa, modo, modo == Modo.NINGUNO ? ConexionGo.Auto.NINGUNO : ConexionGo.Auto.JUNTO, false);
    }

    Connection envolver(Connection real, String fuente, String usuario, String empresa, Modo modo, ConexionGo.Auto auto, boolean lecturas)
            throws SQLException {
        return ConexionGo.envolver(real, modo, auto, lecturas, (xid, sql) -> {
            if (!cola.offer(new Evento(fuente, xid, usuario, empresa, sql, System.currentTimeMillis()))) {
                perdidos.incrementAndGet();
            }
        });
    }

    /** Confirma y devuelve el numero de transaccion; null si no escribio nada. */
    static Long confirmar(Connection c, Modo modo) throws SQLException {
        if (modo == Modo.NINGUNO) {
            c.commit();
            return null;
        }
        String xid;
        try (Statement st = c.createStatement()) {
            // JUNTO: ambas sentencias viajan en el mismo envio, sin ida y vuelta adicional.
            String q = "select pg_current_xact_id_if_assigned()::text";
            st.execute(modo == Modo.JUNTO ? q + "; commit" : q);
            try (ResultSet r = st.getResultSet()) {
                r.next();
                xid = r.getString(1);
            }
        }
        if (modo == Modo.PREGUNTA) {
            c.commit();
        }
        return xid == null ? null : Long.parseLong(xid) & 0xFFFFFFFFL; // el log solo trae 32 bits
    }

    private void enviar() {
        while (activo || !cola.isEmpty()) {
            try {
                Evento e = cola.poll(100, TimeUnit.MILLISECONDS);
                if (e != null) {
                    ObjectNode o = Comun.JSON.createObjectNode().put("f", e.fuente()).put("x", e.xid())
                            .put("usuario", e.usuario()).put("empresa", e.empresa()).put("ts", e.ts());
                    ArrayNode s = o.putArray("sql");
                    e.sql().forEach(s::add);
                    prod.send(new ProducerRecord<>(Comun.GO, e.fuente() + "|" + e.xid(), o.toString()));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    long perdidos() {
        return perdidos.get();
    }

    @Override
    public void close() throws InterruptedException {
        activo = false;
        hilo.join();
        prod.close();
    }
}
