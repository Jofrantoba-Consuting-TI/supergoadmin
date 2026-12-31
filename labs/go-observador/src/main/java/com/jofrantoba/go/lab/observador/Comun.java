package com.jofrantoba.go.lab.observador;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;

/** Utilidades compartidas por las piezas del laboratorio. */
final class Comun {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String KAFKA = env("KAFKA", "kafka:9092");
    static final String PREFIJO = env("PREFIJO", "cdc");
    static final String CRUDO = PREFIJO + ".crudo";
    static final String POSICIONES = PREFIJO + ".posiciones";
    static final String ESQUEMAS = PREFIJO + ".esquemas";
    static final String FUENTES = PREFIJO + ".fuentes";
    /** Filas leidas por las cargas, y avisos: fin de carga (K) y cambio de esquema (E). */
    static final String FILAS = PREFIJO + ".filas";
    static final String AVISOS = PREFIJO + ".avisos";
    /** Estado actual de cada fila, con su clave primaria como clave. */
    static final String COPIA = "copia.filas";
    static final String GO = "go.operaciones";
    static final String AUDITORIA = "auditoria.conciliada";
    static final String PAGOS = "canonico.pagos";
    static final String ALERTAS = "cdc.alertas";

    private Comun() { }

    static String env(String k, String def) {
        String v = System.getenv(k);
        return v == null || v.isBlank() ? def : v;
    }

    static JsonNode leer(String s) {
        try {
            return JSON.readTree(s);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("evento ilegible", e);
        }
    }

    static void log(String s) {
        System.out.println(LocalTime.now().truncatedTo(ChronoUnit.MILLIS) + " " + s);
    }

    static String jdbc(String host) {
        return "jdbc:postgresql://" + host + ":5432/banco";
    }

    /** Bases del laboratorio que usan la carga y la verificacion; el observador no lee esto. */
    static List<String[]> fuentes() {
        return Arrays.stream(env("FUENTES", "banco-a=pg-a,banco-b=pg-b").split(",")).map(s -> s.split("=")).toList();
    }

    static Properties consumidor() {
        Properties p = new Properties();
        p.put("bootstrap.servers", KAFKA);
        p.put("key.deserializer", StringDeserializer.class.getName());
        p.put("value.deserializer", StringDeserializer.class.getName());
        p.put("isolation.level", "read_committed");
        p.put("enable.auto.commit", "false");
        p.put("auto.offset.reset", "earliest");
        return p;
    }

    /** Lee un topico completo (solo lo confirmado) hasta el final conocido al empezar. */
    static List<String[]> leerTodo(String topico, int... particiones) {
        List<String[]> r = new ArrayList<>();
        recorrer(topico, r::add, particiones);
        return r;
    }

    /** Igual que {@link #leerTodo}, sin guardar nada en memoria. */
    static void recorrer(String topico, Consumer<String[]> uso, int... particiones) {
        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(consumidor())) {
            List<TopicPartition> tps = particiones.length > 0
                    ? IntStream.of(particiones).mapToObj(i -> new TopicPartition(topico, i)).toList()
                    : c.partitionsFor(topico).stream().map(i -> new TopicPartition(topico, i.partition())).toList();
            c.assign(tps);
            c.seekToBeginning(tps);
            var fin = c.endOffsets(tps);
            while (tps.stream().anyMatch(t -> c.position(t) < fin.get(t))) {
                c.poll(Duration.ofMillis(200)).forEach(x -> uso.accept(new String[] {x.key(), x.value()}));
            }
        }
    }
}
