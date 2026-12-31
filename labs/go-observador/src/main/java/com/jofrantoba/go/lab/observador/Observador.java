package com.jofrantoba.go.lab.observador;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.CooperativeStickyAssignor;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;

/**
 * Plano de datos. El plano de control dice QUE leer y como; el grupo de consumidores de Kafka reparte las
 * fuentes entre procesos (cada fuente tiene su particion). Que un dueño anterior no publique lo garantiza
 * el vallado de {@link Lector}.
 */
public final class Observador {
    private record Activo(Config config, Lector lector, Thread hilo) { }

    private final Enlace control = new Enlace();
    private final Set<Integer> mias = new HashSet<>();
    private final Map<Integer, Activo> activos = new HashMap<>();
    /** Revision con la que corre cada fuente; no avanza mientras un cambio no se pueda aplicar. */
    private final Map<Integer, Long> aplicada = new HashMap<>();
    private final Map<Integer, Long> reintentar = new HashMap<>();
    private final Map<Integer, String> informado = new HashMap<>();
    private long proximoLatido;

    public static void main(String[] a) {
        new Observador().correr();
    }

    private void correr() {
        control.iniciar();
        Properties p = Comun.consumidor();
        p.put("group.id", "go-observadores-" + Comun.PREFIJO);
        p.put("session.timeout.ms", "6000");
        p.put("heartbeat.interval.ms", "1500");
        p.put("partition.assignment.strategy", CooperativeStickyAssignor.class.getName());
        try (KafkaConsumer<String, String> c = new KafkaConsumer<>(p)) {
            c.subscribe(List.of(Comun.FUENTES), new ConsumerRebalanceListener() {
                @Override
                public void onPartitionsRevoked(Collection<TopicPartition> ps) {
                    for (TopicPartition t : ps) { // sin informar: el estado ya es del nuevo dueño
                        mias.remove(t.partition());
                        informado.remove(t.partition());
                        Activo x = activos.remove(t.partition());
                        if (x != null) {
                            x.lector().detener();
                        }
                    }
                }

                @Override
                public void onPartitionsLost(Collection<TopicPartition> ps) {
                    onPartitionsRevoked(ps);
                }

                @Override
                public void onPartitionsAssigned(Collection<TopicPartition> ps) {
                    ps.forEach(t -> mias.add(t.partition()));
                }
            });
            while (true) {
                c.poll(Duration.ofMillis(100));
                aplicar();
            }
        }
    }

    /** Lleva lo que corre a lo que pide la configuracion. Solo se reinicia la fuente cuya configuracion cambio. */
    private void aplicar() {
        JsonNode doc = control.doc();
        if (doc == null) {
            return;
        }
        long rev = doc.get("rev").asLong();
        Map<Integer, Config> pedidas = new HashMap<>();
        for (JsonNode f : doc.get("fuentes")) {
            int i = f.get("particion").asInt();
            if (mias.contains(i)) {
                try {
                    pedidas.put(i, Config.de(f));
                } catch (RuntimeException e) { // no deberia pasar: PostgreSQL ya valida. Se sigue con lo que habia
                    if (activos.containsKey(i)) {
                        pedidas.put(i, activos.get(i).config());
                    }
                    Comun.log("CONFIGURACION ILEGIBLE " + f.path("fuente") + ": " + e.getMessage());
                }
            }
        }
        for (int i : Set.copyOf(activos.keySet())) {
            Activo x = activos.get(i);
            Config q = pedidas.get(i);
            if (q != null && q.equals(x.config())) {
                aplicada.put(i, rev);
                continue;
            }
            AccesoGo acceso = null;
            AccesoGo.Credencial credencial = null;
            if (q != null && q.activa()) { // primero la credencial nueva: si no se consigue, no se toca lo que funciona
                if (System.nanoTime() < reintentar.getOrDefault(i, Long.MIN_VALUE)) {
                    pedidas.put(i, x.config());
                    continue;
                }
                acceso = new AccesoGo(q);
                try {
                    credencial = acceso.pedir();
                } catch (RuntimeException e) {
                    Comun.log("CAMBIO EN ESPERA " + q.fuente() + ", sigue la configuracion anterior: " + e.getMessage());
                    acceso.close();
                    reintentar.put(i, System.nanoTime() + 3_000_000_000L);
                    pedidas.put(i, x.config());
                    continue;
                }
            }
            x.lector().detener();
            esperar(x.hilo()); // que suelte el slot antes de reabrirlo
            activos.remove(i);
            if (acceso != null) {
                arrancar(i, q, acceso, credencial);
                aplicada.put(i, rev);
            } else {
                if (q == null) {
                    control.informar("RETIRADA", x.config().fuente(), rev, "RETIRADA", null);
                }
            }
        }
        boolean latido = System.nanoTime() > proximoLatido;
        if (latido) {
            proximoLatido = System.nanoTime() + 5_000_000_000L;
        }
        pedidas.forEach((i, q) -> {
            if (q.activa() && !activos.containsKey(i)) {
                Comun.log("ASIGNADA " + q.fuente());
                arrancar(i, q, new AccesoGo(q), null);
                aplicada.put(i, rev);
            } else if (!q.activa()) {
                aplicada.put(i, rev);
            }
            long mia = aplicada.get(i);
            String estado = q.activa() ? activos.get(i).lector().estado() : "PAUSADA";
            String detalle = q.activa() ? activos.get(i).lector().detalle() : null;
            String ahora = estado + "|" + detalle + "|" + mia;
            boolean cambio = !ahora.equals(informado.put(i, ahora));
            if (cambio || latido) {
                control.informar(cambio ? estado : "LATIDO", q.fuente(), mia, estado, detalle);
            }
        });
    }

    private void arrancar(int i, Config q, AccesoGo acceso, AccesoGo.Credencial credencial) {
        Lector l = new Lector(q, acceso, credencial);
        activos.put(i, new Activo(q, l, Thread.ofPlatform().daemon().name("lector-" + q.fuente()).start(l)));
    }

    private static void esperar(Thread h) {
        try {
            h.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
