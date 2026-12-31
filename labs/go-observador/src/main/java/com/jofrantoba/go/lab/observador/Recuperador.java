package com.jofrantoba.go.lab.observador;

import static com.jofrantoba.go.lab.observador.Comun.log;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.postgresql.PGConnection;
import org.postgresql.replication.LogSequenceNumber;
import org.postgresql.replication.PGReplicationStream;

/**
 * Rellena un hueco declarado. No aproxima: lee el log original, archivado por la BD, a traves de una instancia
 * de rescate (un respaldo anterior al hueco que reproduce ese log). Cada operacion sale con su posicion y su
 * transaccion de origen, por lo que Flink la reconoce si ya la tenia. La captura en curso no participa.
 */
public final class Recuperador {
    private static final String SLOT = "go_rescate";
    private static final long SIN_AVANCE_NS = 60_000_000_000L;
    private static final long ADELANTO = 8 << 20;
    private static final long CERCA_MS = 600_000;

    /** Uso: Recuperador fuente jdbc-de-la-instancia-de-rescate [usuario] */
    public static void main(String[] a) throws Exception {
        Config cfg = configuracion(a[0]);
        String usuario = a.length > 2 ? a[2] : "postgres";
        List<JsonNode> pendientes = new ArrayList<>();
        Map<String, JsonNode> ultimos = new HashMap<>();
        for (String[] kv : Comun.leerTodo(Comun.POSICIONES, cfg.particion())) {
            ultimos.put(kv[0], Comun.leer(kv[1]));
        }
        ultimos.forEach((k, v) -> {
            if (k.startsWith(a[0] + "#hueco|") && v.get("estado").asText().equals("PENDIENTE")) {
                pendientes.add(v);
            }
        });
        pendientes.sort((x, y) -> Long.compare(x.get("p").asLong(), y.get("p").asLong()));
        if (pendientes.isEmpty()) {
            log("SIN HUECOS PENDIENTES " + a[0]);
        }
        for (JsonNode h : pendientes) {
            new Recuperador(cfg, h, a[1], usuario).correr();
        }
        System.exit(0);
    }

    static String clave(String fuente, long p) {
        return fuente + "#hueco|" + p;
    }

    private static Config configuracion(String fuente) {
        Enlace e = new Enlace();
        e.iniciar();
        for (int i = 0; i < 60; i++) {
            if (e.doc() != null) {
                for (JsonNode f : e.doc().get("fuentes")) {
                    if (f.get("fuente").asText().equals(fuente)) {
                        return Config.de(f);
                    }
                }
            }
            Lector.dormir(500);
        }
        throw new IllegalStateException("fuente desconocida: " + fuente);
    }

    private final Config cfg;
    private final JsonNode hueco;
    private final String url;
    private final String usuario;
    private final long desde;
    private final long hasta;

    private Recuperador(Config cfg, JsonNode hueco, String url, String usuario) {
        this.cfg = cfg;
        this.hueco = hueco;
        this.url = url;
        this.usuario = usuario;
        this.desde = hueco.get("prev").asLong();
        this.hasta = hueco.get("p").asLong();
    }

    private void correr() throws Exception {
        log("HUECO " + cfg.fuente() + " " + LogSequenceNumber.valueOf(desde) + " -> " + LogSequenceNumber.valueOf(hasta));
        prepararSlot();
        ObjectNode origen;
        try (Connection c = DriverManager.getConnection(url, usuario, ""); Statement st = c.createStatement();
                ResultSet r = st.executeQuery("select current_database(), current_setting('server_version')")) {
            r.next();
            origen = Comun.JSON.createObjectNode().put("f", cfg.fuente()).put("motor", "postgresql").put("vm", r.getString(2).split(" ")[0])
                    .put("vl", Lector.VERSION).put("bd", r.getString(1));
        }
        Thread.ofPlatform().daemon().name("ritmo").start(this::ritmo);
        try (KafkaProducer<byte[], byte[]> prod = productor(); Connection cat = DriverManager.getConnection(url, usuario, "");
                Connection c = DriverManager.getConnection(url, replicacion())) {
            prod.initTransactions();
            Map<Long, List<JsonNode>> go = eventosDeGo();
            try (PGReplicationStream s = c.unwrap(PGConnection.class).getReplicationAPI().replicationStream().logical().withSlotName(SLOT)
                    .withSlotOption("proto_version", "1").withSlotOption("publication_names", cfg.publicacion())
                    .withStatusInterval(2, TimeUnit.SECONDS).start()) {
                copiar(prod, s, new PgOutput(origen, oid -> describir(cat, oid), cfg.incluir().contains("pk")), origen, go);
            }
        }
    }

    private Properties replicacion() {
        Properties p = new Properties();
        p.put("user", usuario);
        p.put("replication", "database");
        p.put("assumeMinServerVersion", "16");
        p.put("preferQueryMode", "simple");
        return p;
    }

    /** Reproduce el log a la par de la lectura: si se adelanta, una limpieza del catalogo invalidaria el slot. */
    private void ritmo() {
        try (Connection c = DriverManager.getConnection(url, usuario, ""); Statement st = c.createStatement()) {
            while (true) {
                try (ResultSet r = st.executeQuery("select case when pg_last_wal_replay_lsn() - coalesce(w.sent_lsn, confirmed_flush_lsn) > " + ADELANTO
                        + " then case when pg_get_wal_replay_pause_state() = 'not paused' then pg_wal_replay_pause()::text end"
                        + " else case when pg_get_wal_replay_pause_state() <> 'not paused' then pg_wal_replay_resume()::text end end"
                        // Contra lo decodificado y no contra lo confirmado: una transaccion grande no se confirma hasta su final.
                        + " from pg_replication_slots s left join pg_stat_replication w on w.pid = s.active_pid where slot_name = '" + SLOT + "'")) {
                    r.next();
                }
                Lector.dormir(10);
            }
        } catch (SQLException e) {
            log("RITMO detenido: " + e.getMessage()); // sin ritmo no hay avance, y sin avance se rechaza la recuperacion
        }
    }

    /** El slot debe empezar ANTES del hueco: es la prueba de que no falta nada al principio. */
    private void prepararSlot() throws SQLException {
        try (Connection c = DriverManager.getConnection(url, usuario, ""); Statement st = c.createStatement()) {
            long inicio = -1;
            try (ResultSet r = st.executeQuery("select confirmed_flush_lsn::text, coalesce(invalidation_reason,'') from pg_replication_slots where slot_name='" + SLOT + "'")) {
                if (r.next()) {
                    if (!r.getString(2).isEmpty()) {
                        throw new IllegalStateException("NO RECUPERADO: la instancia de rescate invalido el slot (" + r.getString(2) + "); restaurar de nuevo");
                    }
                    inicio = 0; // retoma: la primera vez ya se comprobo
                }
            }
            if (inicio < 0) {
                log("CREANDO SLOT en la instancia de rescate");
                // Por el protocolo de replicacion: una consulta normal retendria un snapshot y chocaria con lo que se reproduce.
                Properties p = replicacion();
                p.put("socketTimeout", "120");
                try (Connection x = DriverManager.getConnection(url, p)) {
                    inicio = x.unwrap(PGConnection.class).getReplicationAPI().createReplicationSlot().logical().withSlotName(SLOT)
                            .withOutputPlugin("pgoutput").make().getConsistentPoint().asLong();
                }
                st.execute("select pg_wal_replay_pause()");
                if (inicio > desde) {
                    st.execute("select pg_drop_replication_slot('" + SLOT + "')");
                    throw new IllegalStateException("NO RECUPERADO: el rescate empieza en " + LogSequenceNumber.valueOf(inicio)
                            + ", despues del inicio del hueco. Hace falta un respaldo anterior");
                }
                log("SLOT DE RESCATE desde " + LogSequenceNumber.valueOf(inicio) + ", antes del hueco");
            }
        }
    }

    private void copiar(KafkaProducer<byte[], byte[]> prod, PGReplicationStream s, PgOutput dec, ObjectNode origen, Map<Long, List<JsonNode>> go) throws Exception {
        long hecho = avance();
        byte[] comun = Lector.comun(cfg);
        Bytes sal = new Bytes();
        boolean abierto = false;
        int enLote = 0;
        long txs = 0;
        long ops = 0;
        byte[] cabeza = null;
        byte[] clave = null;
        boolean enTx = false;
        boolean toca = false;
        long pos = 0;
        int n = 0;
        long visto = System.nanoTime();
        long avanzado = 0;
        while (true) {
            ByteBuffer b = s.readPending();
            if (b == null) {
                long recibido = s.getLastReceiveLSN().asLong();
                if (!enTx && recibido > hasta) {
                    break; // el rescate ya paso el final del hueco
                }
                if (!enTx && abierto && System.nanoTime() - visto > 50_000_000) {
                    guardar(prod, "PENDIENTE", hecho);
                    abierto = false;
                    enLote = 0;
                }
                if (recibido != avanzado) {
                    avanzado = recibido;
                    visto = System.nanoTime();
                }
                if (!enTx && !abierto && recibido != 0) {
                    s.setAppliedLSN(s.getLastReceiveLSN()); // log ajeno a la publicacion
                    s.setFlushedLSN(s.getLastReceiveLSN());
                    s.forceUpdateStatus();
                }
                if (System.nanoTime() - visto > SIN_AVANCE_NS) {
                    throw new IllegalStateException("NO RECUPERADO: el rescate no avanza de " + LogSequenceNumber.valueOf(recibido) + "; falta log archivado");
                }
                Lector.dormir(5);
                continue;
            }
            visto = System.nanoTime();
            sal.vaciar();
            if (enTx && cabeza != null) {
                sal.crudo(cabeza).numero(n).crudo(Bytes.de(",\"op\":\"")).uno((char) b.get(b.position())).uno('"')
                        .crudo(Bytes.de(",\"l\":")).numero(s.getLastReceiveLSN().asLong());
                if (cfg.incluir().contains("tc")) {
                    sal.crudo(Bytes.de(",\"tc\":")).numero(System.currentTimeMillis() * 1000);
                }
            }
            char t = dec.leer(b, sal);
            if (t == 'B') {
                pos = dec.lsn;
                if (pos >= hasta) {
                    break; // desde aqui lo tiene el lector normal
                }
                enTx = true;
                n = 0;
                toca = pos > desde && pos > hecho;
                clave = Bytes.de(cfg.fuente() + "|" + cfg.encarnacion() + "|" + pos);
                cabeza = Lector.cabeza(cfg, comun, origen, dec, pos, dec.xid);
            } else if (t == 'O') {
                cabeza = Lector.cabeza(cfg, comun, origen, dec, pos, dec.xid);
            } else if (t == 'C') {
                enTx = false;
                if (toca && n > 0) {
                    ObjectNode f = Comun.JSON.createObjectNode().put("t", "F").put("f", cfg.fuente()).put("e", cfg.encarnacion()).put("p", pos).put("x", dec.xid)
                            .put("total", n).put("ts", dec.tsMicros).put("tc", System.currentTimeMillis() * 1000).put("rec", true);
                    JsonNode g = cercano(go.get(dec.xid), dec.tsMicros / 1000);
                    if (g != null) {
                        f.set("go", g);
                    }
                    prod.send(new ProducerRecord<>(Comun.CRUDO, clave, Bytes.de(f.toString())));
                    txs++;
                    hecho = pos;
                    if (++enLote >= 2000) {
                        guardar(prod, "PENDIENTE", hecho);
                        abierto = false;
                        enLote = 0;
                    }
                }
                if (!abierto) {
                    LogSequenceNumber l = LogSequenceNumber.valueOf(dec.lsnFin);
                    s.setAppliedLSN(l);
                    s.setFlushedLSN(l);
                }
            } else if (t != 0 && toca) {
                n++;
                if (!abierto) {
                    prod.beginTransaction();
                    abierto = true;
                }
                for (String[] d; (d = dec.descripciones.poll()) != null; ) {
                    String huella = d[0];
                    if (Comun.leerTodo(Comun.ESQUEMAS).stream().noneMatch(k -> k[0].equals(huella))) {
                        prod.send(new ProducerRecord<>(Comun.ESQUEMAS, Bytes.de(d[0]), Bytes.de(((ObjectNode) Comun.leer(d[1])).put("rec", true).toString())));
                    }
                }
                prod.send(new ProducerRecord<>(Comun.CRUDO, clave, sal.uno('}').copia()));
                enLote++;
                ops++;
            }
        }
        if (!abierto) {
            prod.beginTransaction();
        }
        prod.send(new ProducerRecord<>(Comun.CRUDO, Bytes.de(clave(cfg.fuente(), hasta)), Bytes.de(Comun.JSON.createObjectNode().put("t", "R")
                .put("f", cfg.fuente()).put("e", cfg.encarnacion()).put("prev", desde).put("p", hasta).toString())));
        guardar(prod, "RECUPERADO", hecho);
        log("HUECO RECUPERADO " + cfg.fuente() + " transacciones=" + txs + " operaciones=" + ops + " (en esta ejecucion)");
    }

    /** El avance se guarda junto con lo publicado: repetir despues de una caida no publica dos veces. */
    private void guardar(KafkaProducer<byte[], byte[]> prod, String estado, long hecho) {
        prod.send(new ProducerRecord<>(Comun.POSICIONES, cfg.particion(), Bytes.de(clave(cfg.fuente(), hasta)),
                Bytes.de(((ObjectNode) hueco.deepCopy()).put("estado", estado).put("hecho", hecho).toString())));
        prod.commitTransaction();
        log("AVANCE " + LogSequenceNumber.valueOf(hecho) + " " + estado);
    }

    private long avance() { // se relee tras vallar a una ejecucion anterior
        long r = 0;
        for (String[] kv : Comun.leerTodo(Comun.POSICIONES, cfg.particion())) {
            if (kv[0].equals(clave(cfg.fuente(), hasta))) {
                r = Comun.leer(kv[1]).path("hecho").asLong(0);
            }
        }
        return r;
    }

    /** En Flink el evento de GO ya vencio. Aqui se relee del topico, que lo conserva por mas tiempo. */
    private Map<Long, List<JsonNode>> eventosDeGo() {
        Map<Long, List<JsonNode>> m = new HashMap<>();
        for (String[] kv : Comun.leerTodo(Comun.GO)) {
            JsonNode j = Comun.leer(kv[1]);
            if (j.get("f").asText().equals(cfg.fuente())) {
                m.computeIfAbsent(j.get("x").asLong(), k -> new ArrayList<>(1)).add(j);
            }
        }
        return m;
    }

    /** El numero de transaccion se reutiliza con los años: debe coincidir tambien la hora. */
    static JsonNode cercano(List<JsonNode> l, long ts) {
        JsonNode r = null;
        long mejor = CERCA_MS;
        for (JsonNode j : l == null ? List.<JsonNode>of() : l) {
            long d = Math.abs(j.get("ts").asLong() - ts);
            if (d < mejor) {
                mejor = d;
                r = j;
            }
        }
        return r;
    }

    private static JsonNode describir(Connection c, int oid) {
        try (PreparedStatement ps = c.prepareStatement(Lector.CATALOGO)) {
            ps.setLong(1, Integer.toUnsignedLong(oid));
            try (ResultSet r = ps.executeQuery()) {
                return r.next() ? Comun.leer(r.getString(1)) : Comun.JSON.createObjectNode();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("catalogo del rescate", e);
        }
    }

    private KafkaProducer<byte[], byte[]> productor() {
        Properties p = new Properties();
        p.put("bootstrap.servers", Comun.KAFKA);
        p.put("key.serializer", ByteArraySerializer.class.getName());
        p.put("value.serializer", ByteArraySerializer.class.getName());
        p.put("transactional.id", "go-rec-" + Comun.PREFIJO + "-" + cfg.fuente());
        p.put("transaction.timeout.ms", "60000");
        p.put("compression.type", "lz4");
        p.put("linger.ms", "5");
        p.put("acks", "all");
        return new KafkaProducer<>(p);
    }
}
