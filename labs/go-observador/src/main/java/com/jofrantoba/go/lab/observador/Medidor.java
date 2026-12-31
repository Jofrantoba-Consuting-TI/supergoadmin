package com.jofrantoba.go.lab.observador;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Locale;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;

/**
 * Medidor neutral: mide a cualquier CDC desde Kafka y leyendo solo lo confirmado.
 * Uso: Medidor nombre topicos tabla minId maxId filas cambios bytesLog [segundosDeGracia]
 *
 * <p>Compara los id recibidos con los de la BD (perdidos y repetidos). La velocidad usa la hora de
 * escritura en Kafka de la segunda mitad de los cambios, sin el arranque.
 */
public final class Medidor {
    public static void main(String[] a) {
        String nombre = a[0];
        List<String> topicos = List.of(a[1].split(","));
        String tabla = a[2];
        int min = Integer.parseInt(a[3]);
        int max = Integer.parseInt(a[4]);
        long filas = Long.parseLong(a[5]);
        long cambios = Long.parseLong(a[6]);
        double bytesLog = Double.parseDouble(a[7]);
        long gracia = a.length > 8 ? Long.parseLong(a[8]) * 1000 : 1500;
        long espera = Long.parseLong(Comun.env("ESPERA", "60")) * 1000;

        BitSet vistos = new BitSet(max - min + 1);
        long repetidos = 0;
        long ajenos = 0;
        long bytes = 0;
        long[] horas = new long[(int) cambios + 1000];
        int n = 0;
        var retrasos = new ArrayList<Double>();
        var p = Comun.consumidor();
        p.put("key.deserializer", ByteArrayDeserializer.class.getName());
        p.put("value.deserializer", ByteArrayDeserializer.class.getName());
        p.put("fetch.max.wait.ms", "5");
        try (KafkaConsumer<byte[], byte[]> c = new KafkaConsumer<>(p)) {
            List<TopicPartition> tps = new ArrayList<>();
            topicos.forEach(t -> c.partitionsFor(t).forEach(i -> tps.add(new TopicPartition(t, i.partition()))));
            c.assign(tps);
            c.seekToBeginning(tps);
            long ultimo = System.currentTimeMillis();
            while (true) {
                var lote = c.poll(Duration.ofMillis(100));
                long ahora = System.currentTimeMillis();
                for (ConsumerRecord<byte[], byte[]> r : lote) {
                    if (r.value() == null) {
                        continue;
                    }
                    String v = new String(r.value(), StandardCharsets.ISO_8859_1);
                    boolean propio = v.startsWith("{\"t\":\"");
                    if (propio && v.charAt(6) != 'C') {
                        continue; // cierre de transaccion: no es un cambio
                    }
                    ultimo = ahora;
                    bytes += r.serializedValueSize() + r.serializedKeySize();
                    if (n < horas.length) {
                        horas[n] = r.timestamp();
                    }
                    n++;
                    if (propio ? !v.contains("\"tb\":\"" + tabla + "\"") : !r.topic().endsWith(tabla)) {
                        continue;
                    }
                    int id = (int) numero(v, propio ? "\"d\":{\"id\":" : "\"after\":{\"id\":");
                    if (id < min || id > max) {
                        ajenos++;
                    } else if (vistos.get(id - min)) {
                        repetidos++;
                    } else {
                        vistos.set(id - min);
                    }
                    int h = v.indexOf("hora=");
                    if (h > 0 && id >= min + (max - min) / 4 && id <= max) { // sin calentamiento ni primer cuarto
                        retrasos.add(ahora - Double.parseDouble(v.substring(h + 5, v.indexOf(';', h))));
                    }
                }
                long quieto = ahora - ultimo;
                if (vistos.cardinality() >= filas && n >= cambios ? quieto > gracia : quieto > espera) {
                    break;
                }
            }
        }
        n = Math.min(n, horas.length);
        Arrays.sort(horas, 0, n);
        double seg = n < 2 ? 0 : (horas[n - 1] - horas[n / 2]) / 1000.0;
        double tasa = seg == 0 ? 0 : (n - n / 2) / seg;
        double total = n < 2 ? 0 : (horas[n - 1] - horas[0]) / 1000.0;
        long perdidos = filas - vistos.cardinality();
        String r = String.format(Locale.ROOT, "%s;%.0f;%.1f;%.1f;%d;%d;%d;%d;%.0f", nombre, tasa, tasa * bytesLog / cambios / 1048576,
                total, n, perdidos, repetidos, ajenos, n == 0 ? 0 : (double) bytes / n);
        if (!retrasos.isEmpty()) {
            List<Double> x = retrasos.stream().sorted().toList();
            r += String.format(Locale.ROOT, ";p50=%.1f;p99=%.1f;max=%.1f", x.get(x.size() / 2), x.get((int) (x.size() * 0.99)), x.get(x.size() - 1));
        }
        System.out.println("MEDIDA;" + r);
    }

    private static long numero(String v, String marca) {
        int i = v.indexOf(marca);
        if (i < 0) {
            return -1;
        }
        i += marca.length();
        if (v.charAt(i) == '"') {
            i++;
        }
        long x = 0;
        for (; Character.isDigit(v.charAt(i)); i++) {
            x = x * 10 + v.charAt(i) - '0';
        }
        return x;
    }

    private Medidor() { }
}
