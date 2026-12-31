package com.jofrantoba.go.lab.observador;

import static com.jofrantoba.go.lab.observador.Comun.log;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jofrantoba.go.sdk.SesionGo;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;

/**
 * Copia tablas sin detener la captura ni escribir en la BD de origen. Cada lote viaja con el snapshot con que se
 * leyo: Flink sabe asi, sin adivinar, que cambios ya incluye. Por eso repetir un lote es inofensivo y varios
 * cargadores pueden repartirse los tramos. El plano de control guarda el avance.
 */
public final class Cargador {
    private static final String VIGENCIA = "interval '15 s'";
    private static final int FALLOS = 5;

    private interface Uso<T> {
        T con(Connection c) throws Exception;
    }

    private final Enlace control = new Enlace();
    private final Boveda.Plano plano = new Boveda.Plano("openbao:database/creds/plano-carga");
    private final String yo = Comun.env("HOSTNAME", "local") + "-" + ProcessHandle.current().pid();
    private final Map<String, AccesoGo> accesos = new HashMap<>();
    private final KafkaProducer<String, String> prod = productor();
    private final KafkaConsumer<String, String> avisos = new KafkaConsumer<>(Comun.consumidor());
    private Connection bd;

    public static void main(String[] a) {
        new Cargador().correr();
    }

    private void correr() {
        control.iniciar();
        avisos.assign(List.of(new TopicPartition(Comun.AVISOS, 0)));
        avisos.seekToBeginning(avisos.assignment()); // repetir un aviso no pide otra carga: es unico por version
        while (true) {
            try {
                if (control.doc() == null) {
                    Lector.dormir(300);
                    continue;
                }
                if (bd == null || plano.vencida()) {
                    cerrarBd();
                    bd = plano.abrir();
                }
                pedirPorEsquema();
                if (!planear() && !trabajar() && !terminar()) {
                    Lector.dormir(300);
                }
            } catch (Exception e) {
                log("REINTENTO carga: " + e.getClass().getSimpleName() + " " + e.getMessage());
                cerrarBd();
                Lector.dormir(1000);
            }
        }
    }

    private void cerrarBd() {
        try {
            if (bd != null) {
                bd.close();
            }
        } catch (SQLException e) {
            log("cierre: " + e.getMessage());
        }
        bd = null;
    }

    private JsonNode fuente(String f) {
        for (JsonNode x : control.doc().get("fuentes")) {
            if (x.get("fuente").asText().equals(f)) {
                return x;
            }
        }
        throw new IllegalStateException("fuente desconocida " + f);
    }

    /** Un ALTER puede cambiar filas sin que el log lo diga (valores por defecto, conversiones): se vuelve a leer la tabla. */
    private void pedirPorEsquema() throws Exception {
        for (var r : avisos.poll(Duration.ZERO)) {
            JsonNode j = Comun.leer(r.value());
            if (j.get("t").asText().equals("E") && fuente(j.get("f").asText()).get("ajustes").path("recargar").asBoolean()) {
                try (PreparedStatement p = bd.prepareStatement("insert into carga(grupo,fuente,tabla,motivo,version) select ?,?,?,?,? where not exists (select 1 from carga where grupo=? and fuente=? and tabla=? and estado='PEDIDA') on conflict do nothing")) {
                    p.setString(1, Comun.PREFIJO);
                    p.setString(2, j.get("f").asText());
                    p.setString(3, j.get("tb").asText());
                    p.setString(4, "esquema " + j.get("dif"));
                    p.setString(5, j.get("es").asText() + "@" + j.get("p").asText());
                    p.setString(6, Comun.PREFIJO); // una ya pedida y sin empezar leera tambien este cambio
                    p.setString(7, j.get("f").asText());
                    p.setString(8, j.get("tb").asText());
                    if (p.executeUpdate() > 0) {
                        log("RECARGA PEDIDA " + j.get("f").asText() + " " + j.get("tb").asText() + " " + j.get("dif"));
                    }
                }
            }
        }
    }

    private <T> T leer(String f, Uso<T> u) throws Exception {
        JsonNode x = fuente(f);
        String cred = x.path("credencial_lectura").asText(null);
        if (cred == null) {
            throw new IllegalStateException("la fuente " + f + " no tiene credencial de lectura");
        }
        AccesoGo a = accesos.computeIfAbsent(f, k -> AccesoGo.deLectura(Config.de(x), cred));
        try (SesionGo g = a.sesion()) {
            Connection c = g.conexion();
            boolean antes = c.getAutoCommit();
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                s.execute("set transaction isolation level repeatable read, read only");
                T r = u.con(c);
                c.commit();
                return r;
            } catch (Exception e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(antes);
            }
        }
    }

    private static String uno(Connection c, String q) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(q)) {
            return r.next() ? r.getString(1) : null;
        }
    }

    private static String lit(String s) {
        return "'" + s.replace("'", "''") + "'";
    }

    private static String id(String s) {
        return '"' + s.replace("\"", "\"\"") + '"';
    }

    /** Divide una tabla en tramos por la primera columna de su clave. */
    private boolean planear() throws Exception {
        bd.setAutoCommit(false);
        try (Statement s = bd.createStatement(); ResultSet r = s.executeQuery("select id, fuente, tabla, lote, tramos, motivo, version, pausa_ms from carga"
                + " where grupo=" + lit(Comun.PREFIJO) + " and estado='PEDIDA' and coalesce(vence, now()) <= now() order by id limit 1 for update skip locked")) {
            if (!r.next()) {
                return false;
            }
            long id = r.getLong(1);
            String f = r.getString(2);
            String tabla = r.getString(3);
            int tramos = r.getInt(5);
            String slot = fuente(f).get("slot").asText();
            String pub = fuente(f).get("publicacion").asText();
            try {
                leer(f, c -> {
                    // El slot debe existir antes de la primera lectura: desde ahi ningun cambio se escapa.
                    if (uno(c, "select 1 from pg_replication_slots where slot_name=" + lit(slot) + " and wal_status <> 'lost'") == null) {
                        ejecutar("update carga set vence=now()+interval '2 s', detalle='espera al lector' where id=" + id);
                        return null;
                    }
                    if (tabla.equals("*")) {
                        try (Statement q = c.createStatement(); ResultSet t = q.executeQuery("select schemaname||'.'||tablename from pg_publication_tables where pubname=" + lit(pub))) {
                            while (t.next()) {
                                ejecutar("insert into carga(grupo,fuente,tabla,motivo,lote,tramos,pausa_ms) select grupo,fuente," + lit(t.getString(1)) + ",motivo,lote,tramos,pausa_ms from carga where id=" + id);
                            }
                        }
                        ejecutar("update carga set estado='LISTA', fin=now() where id=" + id);
                        return null;
                    }
                    List<String[]> pk = clave(c, tabla);
                    if (pk.isEmpty() || uno(c, "select 1 from pg_publication_tables where pubname=" + lit(pub) + " and schemaname||'.'||tablename=" + lit(tabla)) == null) {
                        ejecutar("update carga set estado='RECHAZADA', fin=now(), detalle='sin clave primaria o fuera de la publicacion' where id=" + id);
                        return null;
                    }
                    List<String> cortes = new ArrayList<>();
                    if (Set.of("smallint", "integer", "bigint").contains(pk.get(0)[1]) && tramos > 1) {
                        String col = id(pk.get(0)[0]);
                        String[] mm = uno(c, "select coalesce(min(" + col + "),0)||' '||coalesce(max(" + col + "),0) from " + nombre(tabla)).split(" ");
                        long min = Long.parseLong(mm[0]);
                        double paso = ((double) Long.parseLong(mm[1]) - min) / tramos;
                        for (int i = 1; i < tramos && paso >= 1; i++) {
                            cortes.add(Long.toString(min + (long) (paso * i)));
                        }
                    }
                    for (int i = 0; i <= cortes.size(); i++) { // el primero y el ultimo quedan abiertos
                        ejecutar("insert into tramo(carga,n,desde,hasta) values (" + id + "," + i + "," + (i == 0 ? "null" : lit(cortes.get(i - 1))) + ","
                                + (i == cortes.size() ? "null" : lit(cortes.get(i))) + ")");
                    }
                    ejecutar("update carga set estado='CARGANDO', detalle=null, snapshot=" + lit(uno(c, "select pg_current_snapshot()::text")) + " where id=" + id);
                    log("CARGA " + id + " " + f + " " + tabla + " en " + (cortes.size() + 1) + " tramos");
                    return null;
                });
                bd.commit();
            } catch (Exception e) {
                bd.rollback();
                ejecutar("update carga set vence=now()+interval '3 s', detalle=" + lit(String.valueOf(e.getMessage())) + " where id=" + id);
                bd.commit();
            }
            return true;
        } finally {
            bd.setAutoCommit(true);
        }
    }

    private int ejecutar(String q) throws SQLException {
        try (Statement s = bd.createStatement()) {
            return s.executeUpdate(q);
        }
    }

    private static String nombre(String tabla) {
        int i = tabla.indexOf('.');
        return id(tabla.substring(0, i)) + "." + id(tabla.substring(i + 1));
    }

    private static List<String[]> clave(Connection c, String tabla) throws SQLException {
        List<String[]> l = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("select a.attname, format_type(a.atttypid,a.atttypmod) from pg_index i, unnest(i.indkey::int2[])" // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- SQL fijo de la prueba
                + " with ordinality k(n,o), pg_attribute a where i.indrelid=to_regclass(" + lit(nombre(tabla)) + ") and i.indisprimary and a.attrelid=i.indrelid and a.attnum=k.n order by k.o")) {
            while (r.next()) {
                l.add(new String[] {r.getString(1), r.getString(2)});
            }
        }
        return l;
    }

    /** Toma un tramo libre, o uno cuyo dueño dejo de avanzar, y lo lee hasta terminarlo. */
    private boolean trabajar() throws Exception {
        long carga;
        int n;
        String f;
        String tabla;
        String desde;
        String hasta;
        String ultimo;
        int lote;
        int pausa;
        try (Statement s = bd.createStatement(); ResultSet r = s.executeQuery("update tramo t set duenio=" + lit(yo) + ", vence=now()+" + VIGENCIA
                + " from carga c where c.id=t.carga and (t.carga,t.n) = (select t2.carga,t2.n from tramo t2 join carga c2 on c2.id=t2.carga where c2.grupo=" + lit(Comun.PREFIJO)
                + " and c2.estado='CARGANDO' and t2.estado='PENDIENTE' and coalesce(t2.vence,now())<=now() order by t2.carga,t2.n limit 1 for update of t2 skip locked)"
                + " returning t.carga,t.n,c.fuente,c.tabla,t.desde,t.hasta,t.ultimo::text,c.lote,c.pausa_ms")) {
            if (!r.next()) {
                return false;
            }
            carga = r.getLong(1);
            n = r.getInt(2);
            f = r.getString(3);
            tabla = r.getString(4);
            desde = r.getString(5);
            hasta = r.getString(6);
            ultimo = r.getString(7);
            lote = r.getInt(8);
            pausa = r.getInt(9);
        }
        String donde = " where carga=" + carga + " and n=" + n + " and duenio=" + lit(yo) + " and estado='PENDIENTE'";
        if (ultimo != null) {
            log("RETOMA carga " + carga + " tramo " + n + " desde " + ultimo);
        }
        try {
            while (true) {
                String previo = ultimo;
                Object[] x = leer(f, c -> lote(c, f, tabla, desde, hasta, previo, lote, carga));
                prod.flush(); // el avance se guarda despues de que Kafka tenga las filas
                int filas = (int) x[0];
                ultimo = x[1] == null ? ultimo : (String) x[1];
                boolean fin = filas < lote;
                if (ejecutar("update tramo set filas=filas+" + filas + ", ultimo=" + (ultimo == null ? "null" : lit(ultimo) + "::jsonb")
                        + (fin ? ", estado='LISTO', vence=null" : ", vence=now()+" + VIGENCIA) + donde) == 0) {
                    log("CEDIDO carga " + carga + " tramo " + n);
                    return true;
                }
                if (fin) {
                    return true;
                }
                Lector.dormir(pausa);
            }
        } catch (Exception e) {
            log("FALLO carga " + carga + " tramo " + n + ": " + e.getMessage());
            ejecutar("update tramo set fallos=fallos+1, vence=now()+interval '1 s'" + donde);
            ejecutar("update carga set estado='FALLIDA', fin=now(), detalle=" + lit(String.valueOf(e.getMessage())) + " where id=" + carga + " and estado='CARGANDO'"
                    + " and exists(select 1 from tramo where carga=" + carga + " and fallos>=" + FALLOS + ")");
            return true;
        }
    }

    /** Lee un lote con su snapshot. Las columnas salen de la publicacion en cada lote: el esquema puede cambiar a mitad de la carga. */
    private Object[] lote(Connection c, String f, String tabla, String desde, String hasta, String ultimo, int lote, long carga) throws Exception {
        // El bloqueo va antes del snapshot: TRUNCATE y ALTER con reescritura no respetan los snapshots anteriores,
        // y la tabla se veria vacia. Es el mismo bloqueo de cualquier SELECT.
        try (Statement s = c.createStatement()) {
            s.execute("lock table " + nombre(tabla) + " in access share mode"); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- SQL fijo de la prueba
        }
        String snap = uno(c, "select pg_current_snapshot()::text");
        List<String[]> pk = clave(c, tabla);
        String cols;
        String filtro;
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("select (select string_agg(quote_ident(a),',' order by o) from unnest(attnames) with ordinality u(a,o)), rowfilter" // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- SQL fijo de la prueba
                + " from pg_publication_tables where pubname=" + lit(fuente(f).get("publicacion").asText()) + " and schemaname||'.'||tablename=" + lit(tabla))) {
            if (!r.next()) {
                throw new IllegalStateException("la tabla ya no esta publicada");
            }
            cols = r.getString(1);
            filtro = r.getString(2);
        }
        StringBuilder q = new StringBuilder("select ").append(cols).append(" from ").append(nombre(tabla)).append(" where true");
        if (filtro != null) {
            q.append(" and (").append(filtro).append(')');
        }
        String primera = id(pk.get(0)[0]);
        if (ultimo != null) {
            List<String> nombres = new ArrayList<>();
            List<String> valores = new ArrayList<>();
            JsonNode u = Comun.leer(ultimo);
            for (int i = 0; i < pk.size(); i++) {
                nombres.add(id(pk.get(i)[0]));
                valores.add(lit(u.get(i).asText()) + "::" + pk.get(i)[1]);
            }
            q.append(" and (").append(String.join(",", nombres)).append(") > (").append(String.join(",", valores)).append(')');
        } else if (desde != null) {
            q.append(" and ").append(primera).append(" > ").append(desde);
        }
        if (hasta != null) {
            q.append(" and ").append(primera).append(" <= ").append(hasta);
        }
        q.append(" order by ").append(String.join(",", pk.stream().map(k -> id(k[0])).toList())).append(" limit ").append(lote);
        int filas = 0;
        String fin = null;
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(q.toString())) { // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- SQL fijo de la prueba
            ResultSetMetaData m = r.getMetaData();
            int nc = m.getColumnCount();
            Set<Integer> enteros = new HashSet<>();
            for (int i = 1; i <= nc; i++) {
                if (Set.of("int2", "int4", "int8", "serial", "bigserial", "smallserial").contains(m.getColumnTypeName(i))) {
                    enteros.add(i);
                }
            }
            while (r.next()) {
                ObjectNode d = Comun.JSON.createObjectNode();
                for (int i = 1; i <= nc; i++) {
                    String v = r.getString(i);
                    if (v != null && enteros.contains(i)) {
                        d.put(m.getColumnName(i), Long.parseLong(v));
                    } else {
                        d.put(m.getColumnName(i), v);
                    }
                }
                ArrayNode k = Comun.JSON.createArrayNode();
                pk.forEach(x -> k.add(d.get(x[0]).asText()));
                fin = k.toString();
                ObjectNode o = Comun.JSON.createObjectNode().put("t", "R").put("f", f).put("tb", tabla).put("k", fin).put("g", carga).put("s", snap);
                o.set("d", d);
                prod.send(new ProducerRecord<>(Comun.FILAS, f + "|" + tabla + "|" + fin, o.toString()));
                filas++;
            }
        }
        return new Object[] {filas, fin};
    }

    /** Avisa el fin solo cuando Flink ya aplico, y guardo en un punto de control, todas las filas de la carga. */
    private boolean terminar() throws Exception {
        long id;
        String f;
        String tabla;
        String snap;
        try (Statement s = bd.createStatement(); ResultSet r = s.executeQuery("update carga set vence=now()+" + VIGENCIA + " where id=(select id from carga c where grupo=" + lit(Comun.PREFIJO)
                + " and estado='CARGANDO' and coalesce(vence,now())<=now() and not exists(select 1 from tramo t where t.carga=c.id and t.estado<>'LISTO') order by id limit 1 for update skip locked)"
                + " returning id, fuente, tabla, snapshot")) {
            if (!r.next()) {
                return false;
            }
            id = r.getLong(1);
            f = r.getString(2);
            tabla = r.getString(3);
            snap = r.getString(4);
        }
        Properties p = new Properties();
        p.put("bootstrap.servers", Comun.KAFKA);
        try (Admin a = Admin.create(p); KafkaConsumer<String, String> c = new KafkaConsumer<>(Comun.consumidor())) {
            List<TopicPartition> tps = c.partitionsFor(Comun.FILAS).stream().map(i -> new TopicPartition(Comun.FILAS, i.partition())).toList();
            Map<TopicPartition, Long> meta = c.endOffsets(tps);
            for (int i = 0; i < 40; i++) {
                var hechos = a.listConsumerGroupOffsets("conciliacion").partitionsToOffsetAndMetadata().get();
                if (tps.stream().allMatch(t -> meta.get(t) == 0 || hechos.get(t) != null && hechos.get(t).offset() >= meta.get(t))) {
                    prod.send(new ProducerRecord<>(Comun.AVISOS, f + "|" + tabla, Comun.JSON.createObjectNode().put("t", "K").put("f", f).put("tb", tabla).put("g", id).put("s", snap).toString())).get();
                    ejecutar("update carga set estado='LISTA', vence=null, fin=now() where id=" + id);
                    log("CARGA " + id + " LISTA " + f + " " + tabla);
                    return true;
                }
                Lector.dormir(250);
            }
        }
        return true; // Flink aun no llega: se vuelve a intentar al vencer
    }

    private static KafkaProducer<String, String> productor() {
        Properties p = new Properties();
        p.put("bootstrap.servers", Comun.KAFKA);
        p.put("key.serializer", StringSerializer.class.getName());
        p.put("value.serializer", StringSerializer.class.getName());
        p.put("compression.type", "lz4");
        p.put("linger.ms", "5");
        p.put("acks", "all");
        return new KafkaProducer<>(p);
    }

    private Cargador() { }
}
