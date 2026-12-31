package com.jofrantoba.go.lab.observador;

import static com.jofrantoba.go.lab.observador.Comun.log;

import com.fasterxml.jackson.databind.JsonNode;
import com.jofrantoba.go.sdk.SesionGo;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.ByteBuffer;
import java.sql.PreparedStatement;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.InvalidProducerEpochException;
import org.apache.kafka.common.errors.ProducerFencedException;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.postgresql.PGConnection;
import org.postgresql.replication.LogSequenceNumber;
import org.postgresql.replication.PGReplicationStream;

/**
 * Dueño de UNA fuente: lee su log y publica cambios crudos en Kafka.
 *
 * <p>Garantias: (1) al motor se le confirma solo lo que Kafka ya guardo, asi que una caida repite
 * pero no pierde; (2) el {@code transactional.id} es la fuente, asi que Kafka rechaza a un dueño
 * anterior que "revive"; (3) cambios y posicion se guardan en la misma transaccion de Kafka, tambien
 * la posicion dentro de una transaccion grande a medias: al volver no se publica nada dos veces.
 *
 * <p>Los datos fijos de cada tabla se publican una vez por version en {@code *.esquemas} y cada cambio
 * lleva su version ({@code es}). La configuracion ({@code incluir}) decide cuales van ademas dentro de cada
 * cambio, para quien consume sin Flink.
 */
final class Lector implements Runnable {
    static final long INICIO = -1;
    static final String VERSION = "0.3-lab";
    /** Confirmar detiene la lectura: sin trabajo pendiente se confirma ya; con flujo intenso, gastando como maximo 1/5 del tiempo. */
    private static final int DESCANSO = 4;
    private static final byte[] CAMBIO = Bytes.de("{\"t\":\"C\"");
    private static final byte[] CIERRE = Bytes.de("{\"t\":\"F\"");
    private static final byte[] XID = Bytes.de(",\"x\":");
    private static final byte[] N = Bytes.de(",\"n\":");
    private static final byte[] OP = Bytes.de(",\"op\":\"");
    private static final byte[] TOTAL = Bytes.de(",\"total\":");
    private static final byte[] LSN = Bytes.de(",\"l\":");
    private static final byte[] CAPTURA = Bytes.de(",\"tc\":");
    private static final byte[] NACIO = Bytes.de(",\"or\":");
    private static final byte[] TS = Bytes.de(",\"ts\":");
    private static final byte[] PREV = Bytes.de(",\"prev\":");

    private final Config cfg;
    private final String fuente;
    private final byte[] comun;
    /** Fuente, motor, version y base. */
    private ObjectNode origen;
    /** Transaccion que quedo publicada en parte, y cuantos de sus cambios ya estan en Kafka. */
    private long posAMedias;
    private int yaPublicados;
    private volatile boolean activo = true;

    private volatile String estado = "INICIANDO";
    private volatile String detalle;

    private final AccesoGo acceso;
    /** Credencial ya pedida para la siguiente conexion: primero se consigue la nueva y despues se suelta la actual. */
    private final AtomicReference<AccesoGo.Credencial> relevo = new AtomicReference<>();
    private volatile AccesoGo.Credencial enUso;
    private final Map<Integer, JsonNode> descritas = new HashMap<>();
    /** Ultima version conocida de cada tabla: asi se nota un cambio ocurrido mientras nadie leia. */
    private Map<String, JsonNode> versiones = new HashMap<>();

    /** @param credencial la de la primera conexion, o null para pedirla al empezar */
    Lector(Config cfg, AccesoGo acceso, AccesoGo.Credencial credencial) {
        this.cfg = cfg;
        this.acceso = acceso;
        this.relevo.set(credencial);
        this.fuente = cfg.fuente();
        // La encarnacion sube al restaurar la BD de un respaldo: las posiciones del log podrian repetirse.
        this.comun = comun(cfg);
    }

    static byte[] comun(Config cfg) {
        return new Bytes().crudo(Bytes.de(",\"f\":")).texto(cfg.fuente()).crudo(Bytes.de(",\"e\":")).texto(cfg.encarnacion()).crudo(Bytes.de(",\"p\":")).copia();
    }

    String estado() {
        return estado;
    }

    String detalle() {
        return detalle;
    }

    void detener() {
        activo = false;
    }

    @Override
    public void run() {
        Thread.ofVirtual().name("credencial-" + fuente).start(this::vigilarCredencial);
        while (activo) {
            try {
                sesion();
            } catch (Exception e) {
                if (vallado(e)) {
                    log("VALLADO " + fuente + ": otro observador es el dueño; no publico nada mas");
                    estado = "VALLADO";
                    dormir(8000); // si de verdad perdi la fuente, aqui ya me avisaron y activo=false
                    continue;
                }
                detalle = e.getClass().getSimpleName() + " " + e.getMessage();
                estado = "REINTENTO";
                log("REINTENTO " + fuente + ": " + e.getClass().getSimpleName() + " " + e.getMessage());
                dormir(1000);
            }
        }
        AccesoGo.Credencial sobra = relevo.getAndSet(null);
        if (sobra != null) {
            sobra.liberar();
        }
        acceso.close();
        log("SUELTO " + fuente);
    }

    private void vigilarCredencial() {
        while (activo) {
            dormir(1000);
            AccesoGo.Credencial c = enUso;
            if (c == null || relevo.get() != null) {
                continue;
            }
            try {
                if (c.porCambiar()) {
                    AccesoGo.Credencial nueva = acceso.pedir();
                    if (!activo || !relevo.compareAndSet(null, nueva)) {
                        nueva.liberar();
                    }
                }
            } catch (RuntimeException e) { // OpenBao o el registro no responden: se sigue con la conexion actual
                log("CREDENCIAL " + fuente + " sin relevo todavia: " + e.getMessage());
                dormir(2000);
            }
        }
    }

    static boolean vallado(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof ProducerFencedException || t instanceof InvalidProducerEpochException) {
                return true;
            }
        }
        return false;
    }

    private void sesion() throws Exception {
        try (KafkaProducer<byte[], byte[]> prod = productor()) {
            prod.initTransactions(); // desde aqui, cualquier dueño anterior queda vallado
            long ultima = posicionGuardada();
            versiones = versiones(fuente);
            ultima = prepararSlot(prod, ultima);
            Properties p = new Properties();
            p.put("replication", "database");
            p.put("assumeMinServerVersion", "16");
            p.put("preferQueryMode", "simple");
            p.put("socketFactory", SocketAcumulador.class.getName());
            p.put("socketFactoryArg", Long.toString(cfg.pausaUs()));
            p.put("receiveBufferSize", Integer.toString(cfg.ventana()));
            while (activo) { // cada vuelta es una credencial; el productor de Kafka se conserva
                ultima = conectar(prod, p, ultima);
                yaPublicados = 0; // se releva siempre entre transacciones
            }
        }
    }

    private long conectar(KafkaProducer<byte[], byte[]> prod, Properties p, long ultima) throws Exception {
        AccesoGo.Credencial cred = relevo.getAndSet(null);
        if (cred == null) {
            cred = acceso.pedir();
        }
        long hasta = ultima;
        boolean leido = false;
        try (Connection c = cred.abrir(p); PGReplicationStream s = abrirLog(c)) {
            enUso = cred;
            detalle = null;
            estado = "LEYENDO";
            log("LEYENDO " + fuente + " desde " + LogSequenceNumber.valueOf(Math.max(0, ultima)));
            hasta = leer(prod, s, ultima, new PgOutput(origen, this::describir, cfg.incluir().contains("pk"), versiones));
            leido = true;
        } catch (SQLException e) {
            if (!leido) {
                throw e;
            }
            log("cierre brusco de la conexion relevada de " + fuente + ": " + e.getMessage()); // ya no quedaba nada por leer en ella
        } finally {
            enUso = null;
            AccesoGo.Credencial vieja = cred;
            Thread.ofVirtual().start(vieja::liberar); // revocar no demora la lectura
        }
        return hasta;
    }

    /** Tras un relevo, el motor puede tardar un instante en soltar el slot de la conexion anterior. */
    private PGReplicationStream abrirLog(Connection c) throws SQLException {
        for (int i = 0; ; i++) {
            try {
                return c.unwrap(PGConnection.class).getReplicationAPI().replicationStream().logical()
                        .withSlotName(cfg.slot()).withSlotOption("proto_version", "1")
                        .withSlotOption("publication_names", cfg.publicacion())
                        .withStatusInterval(2, TimeUnit.SECONDS).start();
            } catch (SQLException e) {
                if (!"55006".equals(e.getSQLState()) || i == 40) { // 55006: el slot sigue en uso
                    throw e;
                }
                dormir(50);
            }
        }
    }

    static final String CATALOGO = "select json_build_object("
            + "'pk',(select json_agg(a.attname order by k.o) from pg_index i, unnest(i.indkey::int2[]) with ordinality k(n,o), pg_attribute a"
            + " where i.indrelid=t.oid and i.indisprimary and a.attrelid=t.oid and a.attnum=k.n),"
            + "'tipos',(select json_object_agg(a.attname, format_type(a.atttypid,a.atttypmod)) from pg_attribute a"
            + " where a.attrelid=t.oid and a.attnum>0 and not a.attisdropped),"
            + "'nums',(select json_object_agg(a.attname, a.attnum) from pg_attribute a"
            + " where a.attrelid=t.oid and a.attnum>0 and not a.attisdropped))::text from pg_class t where t.oid=?::int8::oid";

    /** Si GO no puede dar una conexion, vale la ultima descripcion conocida; una tabla nueva si tiene que esperar. */
    private JsonNode describir(int oid) {
        try {
            JsonNode n = CompletableFuture.supplyAsync(() -> consultar(oid)).get(5, TimeUnit.SECONDS);
            descritas.put(oid, n);
            return n;
        } catch (Exception e) {
            JsonNode n = descritas.get(oid);
            if (n == null) {
                throw new IllegalStateException("sin catalogo para describir una tabla nueva", e);
            }
            return n;
        }
    }

    private JsonNode consultar(int oid) {
        try (SesionGo g = acceso.sesion(); PreparedStatement ps = g.conexion().prepareStatement(CATALOGO)) {
            ps.setLong(1, Integer.toUnsignedLong(oid));
            try (ResultSet r = ps.executeQuery()) {
                return r.next() ? Comun.leer(r.getString(1)) : Comun.JSON.createObjectNode();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("catalogo", e);
        }
    }

    /** Parte comun a todos los cambios de una transaccion; termina justo antes del numero de orden. */
    static byte[] cabeza(Config cfg, byte[] comun, ObjectNode origen, PgOutput dec, long pos, long xid) {
        Bytes s = new Bytes().crudo(CAMBIO).crudo(comun).numero(pos).crudo(XID).numero(xid);
        if (cfg.incluir().contains("ts")) {
            s.crudo(TS).numero(dec.tsMicros);
        }
        for (String k : List.of("motor", "vm", "vl", "bd")) {
            if (cfg.incluir().contains(k)) {
                s.uno(',').texto(k).uno(':').texto(origen.get(k).asText());
            }
        }
        if (cfg.incluir().contains("snap")) {
            s.crudo(Bytes.de(",\"snap\":false")); // aun no hay carga inicial
        }
        if (cfg.incluir().contains("or")) {
            s.crudo(NACIO);
            if (dec.nacioEn == null) {
                s.crudo(Bytes.de("null"));
            } else {
                s.texto(dec.nacioEn);
            }
        }
        return s.crudo(N).copia();
    }

    private static long ahoraMicros() {
        Instant i = Instant.now();
        return i.getEpochSecond() * 1_000_000 + i.getNano() / 1000;
    }

    /** Lee hasta que haya que cambiar de credencial o detenerse; devuelve la ultima posicion publicada. */
    private long leer(KafkaProducer<byte[], byte[]> prod, PGReplicationStream s, long ultima, PgOutput dec) throws Exception {
        Bytes sal = new Bytes();
        boolean conCaptura = cfg.incluir().contains("tc");
        long loteNs = cfg.loteMs() * 1_000_000;
        boolean loteAbierto = false;
        boolean enTx = false;
        int enLote = 0;
        long inicioLote = 0;
        long posLote = ultima;
        long finLote = 0;
        long pos = 0;
        long xid = 0;
        int n = 0;
        boolean omitir = false;
        boolean[] intenso = SocketAcumulador.intenso();
        long finCommit = 0;
        long costoCommit = 0;
        byte[] clave = null;
        byte[] cabezaTx = null; // comun a todos los cambios de la transaccion
        while (activo) {
            ByteBuffer b = s.readPending();
            if (b != null) {
                // Se escribe la cabeza antes de saber el tipo: casi siempre es un cambio.
                sal.vaciar();
                if (enTx) {
                    sal.crudo(cabezaTx).numero(n).crudo(OP).uno((char) b.get(b.position())).uno('"')
                            .crudo(LSN).numero(s.getLastReceiveLSN().asLong());
                    if (conCaptura) {
                        sal.crudo(CAPTURA).numero(ahoraMicros());
                    }
                }
                char t = dec.leer(b, sal);
                if (t == 'B') {
                    enTx = true;
                    pos = dec.lsn;
                    xid = dec.xid;
                    n = 0;
                    omitir = !cfg.reenviar() && pos <= ultima;
                    clave = Bytes.de(clave(pos));
                    cabezaTx = cabeza(cfg, comun, origen, dec, pos, xid);
                } else if (t == 'O') {
                    cabezaTx = cabeza(cfg, comun, origen, dec, pos, xid);
                } else if (t == 'C') {
                    enTx = false;
                    if (n > 0 && !omitir) {
                        sal.vaciar().crudo(CIERRE).crudo(comun).numero(pos).crudo(XID).numero(xid)
                                .crudo(TOTAL).numero(n).crudo(TS).numero(dec.tsMicros).crudo(CAPTURA).numero(ahoraMicros());
                        if (dec.nacioEn != null) {
                            sal.crudo(NACIO).texto(dec.nacioEn);
                        }
                        if (pos > ultima) {
                            sal.crudo(PREV).numero(ultima);
                            ultima = pos;
                            posLote = pos;
                        } // sin prev: es un reenvio de algo ya publicado
                        if (!loteAbierto) {
                            prod.beginTransaction();
                            loteAbierto = true;
                            inicioLote = System.nanoTime();
                        }
                        prod.send(new ProducerRecord<>(Comun.CRUDO, clave, sal.uno('}').copia()));
                        enLote++;
                    }
                    finLote = dec.lsnFin;
                } else if (t != 0 && !omitir) {
                    n++;
                    if (n <= yaPublicados && pos == posAMedias) {
                        continue; // el dueño anterior alcanzo a publicarlo antes de morir
                    }
                    if (!loteAbierto) {
                        prod.beginTransaction();
                        loteAbierto = true;
                        inicioLote = System.nanoTime();
                    }
                    for (String[] d; (d = dec.descripciones.poll()) != null; ) {
                        prod.send(new ProducerRecord<>(Comun.ESQUEMAS, Bytes.de(d[0]), Bytes.de(d[1])));
                    }
                    for (String[] d; (d = dec.cambios.poll()) != null; ) {
                        log("ESQUEMA CAMBIADO " + d[1]);
                        prod.send(new ProducerRecord<>(Comun.AVISOS, Bytes.de(d[0]), Bytes.de(d[1])));
                    }
                    prod.send(new ProducerRecord<>(Comun.CRUDO, clave, sal.uno('}').copia()));
                    enLote++;
                }
            }
            boolean confirmar = false;
            if (loteAbierto) {
                long ahora = System.nanoTime();
                long edad = ahora - inicioLote;
                boolean libre = b == null && !enTx;
                confirmar = enLote >= cfg.lote() || !enTx && relevo.get() != null || (intenso[0]
                        ? edad > Math.min(loteNs, 10 * costoCommit) || libre && ahora - finCommit >= DESCANSO * costoCommit
                        : libre || edad > Math.min(costoCommit, 20_000_000)); // tranquilo: tanto tiempo juntando como confirmando
            }
            if (confirmar) {
                boolean aMedias = enTx && !omitir && n > 0;
                if (posLote != INICIO || aMedias) {
                    ObjectNode o = Comun.JSON.createObjectNode().put("e", cfg.encarnacion()).put("p", posLote);
                    if (aMedias) {
                        o.put("tp", pos).put("tn", n);
                    }
                    prod.send(new ProducerRecord<>(Comun.POSICIONES, cfg.particion(), Bytes.de(fuente), Bytes.de(o.toString())));
                }
                long antes = System.nanoTime();
                prod.commitTransaction(); // falla aqui si otro observador tomo la fuente
                finCommit = System.nanoTime();
                costoCommit = finCommit - antes;
                loteAbierto = false;
                enLote = 0;
            }
            if (!loteAbierto && finLote != 0) {
                confirmar(s, LogSequenceNumber.valueOf(finLote));
                finLote = 0;
            }
            if (!loteAbierto && !enTx && relevo.get() != null) {
                log("CREDENCIAL " + fuente + " relevada");
                return ultima;
            }
            if (b == null) {
                if (!loteAbierto && !enTx && s.getLastReceiveLSN().asLong() != 0) {
                    confirmar(s, s.getLastReceiveLSN()); // log ajeno a la publicacion: que no se acumule
                }
                LockSupport.parkNanos(200_000);
            }
        }
        if (loteAbierto) {
            prod.abortTransaction(); // lo repetira el siguiente dueño
        }
        return ultima;
    }

    private static void confirmar(PGReplicationStream s, LogSequenceNumber lsn) {
        s.setAppliedLSN(lsn);
        s.setFlushedLSN(lsn);
    }

    /** Crea el slot si falta. Si el motor lo invalido, declara el hueco: nunca lo oculta. */
    private long prepararSlot(KafkaProducer<byte[], byte[]> prod, long ultima) throws SQLException {
        try (SesionGo g = acceso.sesion(); Statement st = g.conexion().createStatement()) {
            try (ResultSet r = st.executeQuery("select current_database(), current_setting('server_version')")) {
                r.next();
                origen = Comun.JSON.createObjectNode().put("f", fuente).put("motor", "postgresql").put("vm", r.getString(2).split(" ")[0])
                        .put("vl", VERSION).put("bd", r.getString(1));
            }
            String estado = null;
            try (ResultSet r = st.executeQuery("select wal_status from pg_replication_slots where slot_name='" + cfg.slot() + "'")) {
                if (r.next()) {
                    estado = r.getString(1);
                }
            }
            if ("lost".equals(estado)) {
                log("SLOT PERDIDO " + fuente + ": el motor descarto log sin leer para protegerse");
                st.execute("select pg_drop_replication_slot('" + cfg.slot() + "')");
                estado = null;
            }
            if (estado != null) {
                return ultima;
            }
            long nueva;
            try (ResultSet r = st.executeQuery("select lsn::text from pg_create_logical_replication_slot('" + cfg.slot() + "','pgoutput')")) {
                r.next();
                nueva = LogSequenceNumber.valueOf(r.getString(1)).asLong();
            }
            log("SLOT CREADO " + fuente);
            if (ultima == INICIO) {
                return ultima;
            }
            ObjectNode o = Comun.JSON.createObjectNode().put("t", "H").put("f", fuente).put("e", cfg.encarnacion())
                    .put("prev", ultima).put("p", nueva);
            prod.beginTransaction();
            prod.send(new ProducerRecord<>(Comun.CRUDO, Bytes.de(clave(nueva)), Bytes.de(o.toString())));
            prod.send(new ProducerRecord<>(Comun.POSICIONES, cfg.particion(), Bytes.de(fuente),
                    Bytes.de(Comun.JSON.createObjectNode().put("e", cfg.encarnacion()).put("p", nueva).toString())));
            prod.send(new ProducerRecord<>(Comun.POSICIONES, cfg.particion(), Bytes.de(Recuperador.clave(fuente, nueva)),
                    Bytes.de(o.deepCopy().put("estado", "PENDIENTE").toString()))); // lo que queda por recuperar
            prod.commitTransaction();
            log("HUECO DECLARADO " + fuente + " " + LogSequenceNumber.valueOf(ultima) + " -> " + LogSequenceNumber.valueOf(nueva));
            return nueva;
        }
    }

    static Map<String, JsonNode> versiones(String fuente) {
        Map<String, JsonNode> m = new HashMap<>();
        for (String[] kv : Comun.leerTodo(Comun.ESQUEMAS)) {
            JsonNode j = Comun.leer(kv[1]);
            if (j.get("f").asText().equals(fuente) && !j.has("rec")) { // "rec": version antigua, vista al recuperar un hueco
                m.put(j.get("sc").asText() + "." + j.get("tb").asText(), j);
            }
        }
        return m;
    }

    private long posicionGuardada() {
        long p = INICIO;
        yaPublicados = 0;
        for (String[] kv : Comun.leerTodo(Comun.POSICIONES, cfg.particion())) {
            if (!kv[0].equals(fuente)) {
                continue; // huecos y avance de su recuperacion
            }
            JsonNode v = Comun.leer(kv[1]);
            boolean vigente = v.get("e").asText().equals(cfg.encarnacion());
            p = vigente ? v.get("p").asLong() : INICIO;
            yaPublicados = vigente && !cfg.reenviar() ? v.path("tn").asInt(0) : 0;
            posAMedias = v.path("tp").asLong(0);
        }
        return p;
    }

    private String clave(long pos) {
        return fuente + "|" + cfg.encarnacion() + "|" + pos;
    }

    private KafkaProducer<byte[], byte[]> productor() {
        Properties p = new Properties();
        p.put("bootstrap.servers", Comun.KAFKA);
        p.put("key.serializer", ByteArraySerializer.class.getName());
        p.put("value.serializer", ByteArraySerializer.class.getName());
        p.put("transactional.id", "go-obs-" + Comun.PREFIJO + "-" + fuente);
        p.put("transaction.timeout.ms", "10000");
        p.put("compression.type", cfg.compresion());
        p.put("linger.ms", "5");
        p.put("batch.size", "262144");
        p.put("acks", "all");
        return new KafkaProducer<>(p);
    }

    static void dormir(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
