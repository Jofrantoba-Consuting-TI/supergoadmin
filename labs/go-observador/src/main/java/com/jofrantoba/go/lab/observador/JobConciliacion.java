package com.jofrantoba.go.lab.observador;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Map;
import java.util.TreeMap;
import org.apache.flink.api.common.eventtime.WatermarkStrategy;
import org.apache.flink.api.common.functions.OpenContext;
import org.apache.flink.api.common.serialization.SimpleStringSchema;
import org.apache.flink.api.common.state.MapState;
import org.apache.flink.api.common.state.MapStateDescriptor;
import org.apache.flink.api.common.state.ReadOnlyBroadcastState;
import org.apache.flink.api.common.state.ValueState;
import org.apache.flink.api.common.state.ValueStateDescriptor;
import org.apache.flink.api.common.typeinfo.TypeHint;
import org.apache.flink.api.common.typeinfo.TypeInformation;
import org.apache.flink.api.java.tuple.Tuple3;
import org.apache.flink.connector.base.DeliveryGuarantee;
import org.apache.flink.connector.kafka.sink.KafkaRecordSerializationSchema;
import org.apache.flink.connector.kafka.sink.KafkaSink;
import org.apache.flink.connector.kafka.source.KafkaSource;
import org.apache.flink.connector.kafka.source.enumerator.initializer.OffsetsInitializer;
import org.apache.flink.streaming.api.datastream.BroadcastStream;
import org.apache.flink.streaming.api.datastream.DataStream;
import org.apache.flink.streaming.api.datastream.SingleOutputStreamOperator;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.streaming.api.functions.ProcessFunction;
import org.apache.flink.streaming.api.functions.KeyedProcessFunction;
import org.apache.flink.streaming.api.functions.co.KeyedBroadcastProcessFunction;
import org.apache.flink.streaming.api.functions.co.KeyedCoProcessFunction;
import org.apache.flink.util.Collector;
import org.apache.flink.util.OutputTag;

/** Conciliacion: quita duplicados por posicion, detecta huecos, atribuye al usuario y traduce. */
public final class JobConciliacion {
    private static final TypeInformation<Tuple3<String, String, String>> SALIDA = TypeInformation.of(new TypeHint<>() { });
    private static final OutputTag<Tuple3<String, String, String>> ALERTAS = new OutputTag<>("alertas", SALIDA);
    private static final MapStateDescriptor<String, String> ESQUEMAS = new MapStateDescriptor<>("esquemas", String.class, String.class);
    private static final long PLAZO = 15_000;
    private static final long OLVIDO = 3_600_000;

    public static void main(String[] a) throws Exception {
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        DataStream<String> crudo = env.fromSource(fuente(Comun.CRUDO), WatermarkStrategy.noWatermarks(), "cdc").uid("cdc");
        DataStream<String> go = env.fromSource(fuente(Comun.GO), WatermarkStrategy.noWatermarks(), "go").uid("go");

        SingleOutputStreamOperator<String> tx = crudo.filter(s -> !esHueco(s))
                .keyBy(s -> { JsonNode j = Comun.leer(s); return idTx(j); })
                .process(new Completar()).uid("completar").name("1 duplicados y completitud");

        SingleOutputStreamOperator<Tuple3<String, String, String>> cadena = crudo.filter(JobConciliacion::esHueco)
                .union(tx.map(JobConciliacion::resumen))
                .keyBy(s -> { JsonNode j = Comun.leer(s); return j.get("f").asText() + "|" + j.get("e").asText(); })
                .process(new Cadena()).uid("cadena").name("2 huecos");

        BroadcastStream<String> esquemas = env.fromSource(fuente(Comun.ESQUEMAS), WatermarkStrategy.noWatermarks(), "esquemas")
                .uid("esquemas").broadcast(ESQUEMAS);
        SingleOutputStreamOperator<String> completas = tx.keyBy(s -> Comun.leer(s).get("id").asText()).connect(esquemas)
                .process(new Enriquecer()).uid("enriquecer").name("origen y esquema");

        SingleOutputStreamOperator<Tuple3<String, String, String>> auditoria = completas
                .keyBy(s -> { JsonNode j = Comun.leer(s); return j.get("f").asText() + "|" + j.get("x").asLong(); })
                .connect(go.keyBy(s -> { JsonNode j = Comun.leer(s); return j.get("f").asText() + "|" + j.get("x").asLong(); }))
                .process(new Atribuir()).uid("atribuir").name("3 GO con BD");

        SingleOutputStreamOperator<Tuple3<String, String, String>> canonico = completas.process(new Traducir()).returns(SALIDA)
                .uid("traducir").name("4 modelo canonico");

        DataStream<String> avisos = env.fromSource(fuente(Comun.AVISOS), WatermarkStrategy.noWatermarks(), "avisos").uid("avisos");
        SingleOutputStreamOperator<Tuple3<String, String, String>> esquema = avisos.filter(s -> s.startsWith("{\"t\":\"E\""))
                .map(s -> alerta(s.contains("\"es\":\"incompleta\"") ? "FILA_INCOMPLETA" : "ESQUEMA_CAMBIADO", Comun.leer(s).get("tb").asText(), Comun.leer(s))).returns(SALIDA).uid("cambio-esquema");
        SingleOutputStreamOperator<Tuple3<String, String, String>> copia = env.fromSource(fuente(Comun.FILAS), WatermarkStrategy.noWatermarks(), "filas").uid("filas")
                .union(completas.flatMap(Copiar::separar).returns(String.class))
                .keyBy(Copiar::deFila)
                .connect(avisos.union(completas.flatMap(Copiar::vaciados).returns(String.class)).broadcast(Copiar.VACIADAS))
                .process(new Copiar()).uid("copiar").name("5 copia de tablas");

        KafkaSink<Tuple3<String, String, String>> destino = KafkaSink.<Tuple3<String, String, String>>builder()
                .setBootstrapServers(Comun.KAFKA)
                .setRecordSerializer(KafkaRecordSerializationSchema.<Tuple3<String, String, String>>builder()
                        .setTopicSelector(t -> t.f0)
                        .setKeySerializationSchema(t -> t.f1.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                        .setValueSerializationSchema(t -> t.f2.isEmpty() ? null : t.f2.getBytes(java.nio.charset.StandardCharsets.UTF_8)).build())
                .setDeliveryGuarantee(DeliveryGuarantee.EXACTLY_ONCE)
                .setTransactionalIdPrefix("conciliacion")
                .setProperty("transaction.timeout.ms", "300000").build();
        auditoria.union(canonico, cadena, copia, completas.flatMap(Copiar::incompletas).returns(SALIDA).uid("incompletas"), esquema, tx.getSideOutput(ALERTAS), completas.getSideOutput(ALERTAS), auditoria.getSideOutput(ALERTAS))
                .sinkTo(destino).uid("destino").name("Kafka una sola vez");
        env.execute("go-conciliacion");
    }

    private static KafkaSource<String> fuente(String topico) {
        return KafkaSource.<String>builder().setBootstrapServers(Comun.KAFKA).setTopics(topico).setGroupId("conciliacion")
                .setStartingOffsets(OffsetsInitializer.earliest()).setProperty("isolation.level", "read_committed")
                .setValueOnlyDeserializer(new SimpleStringSchema()).build();
    }

    private static boolean esHueco(String s) {
        return s.startsWith("{\"t\":\"H\"") || s.startsWith("{\"t\":\"R\"");
    }

    static String idTx(JsonNode j) {
        return j.get("f").asText() + "|" + j.get("e").asText() + "|" + j.get("p").asLong();
    }

    private static String resumen(String s) {
        ObjectNode o = (ObjectNode) Comun.leer(s);
        o.remove("cambios");
        return o.toString();
    }

    private static Tuple3<String, String, String> alerta(String tipo, String clave, JsonNode detalle) {
        ObjectNode o = Comun.JSON.createObjectNode().put("alerta", tipo).put("clave", clave);
        o.set("detalle", detalle);
        return Tuple3.of(Comun.ALERTAS, clave, o.toString());
    }

    /** Emite cada transaccion una vez, solo cuando llegaron todas sus operaciones. */
    static final class Completar extends KeyedProcessFunction<String, String, String> {
        private transient MapState<Integer, String> ops;
        private transient ValueState<Integer> cuenta;
        private transient ValueState<String> fin;
        /** Instante en que se olvida que ya se emitio; null si aun no se emite. */
        private transient ValueState<Long> emitida;

        @Override
        public void open(OpenContext c) {
            ops = getRuntimeContext().getMapState(new MapStateDescriptor<>("ops", Integer.class, String.class));
            cuenta = getRuntimeContext().getState(new ValueStateDescriptor<>("cuenta", Integer.class));
            fin = getRuntimeContext().getState(new ValueStateDescriptor<>("fin", String.class));
            emitida = getRuntimeContext().getState(new ValueStateDescriptor<>("emitida", Long.class));
        }

        @Override
        public void processElement(String s, Context ctx, Collector<String> out) throws Exception {
            if (emitida.value() != null) {
                return; // reenvio de una transaccion ya emitida
            }
            JsonNode j = Comun.leer(s);
            int n = cuenta.value() == null ? 0 : cuenta.value();
            if (n == 0 && fin.value() == null) {
                ctx.timerService().registerProcessingTimeTimer(ctx.timerService().currentProcessingTime() + 2 * PLAZO);
            }
            if (j.get("t").asText().equals("F")) {
                // Un reenvio no trae "prev"; si el original si lo trajo, se conserva.
                if (fin.value() == null || j.has("prev")) {
                    fin.update(s);
                }
            } else if (!ops.contains(j.get("n").asInt())) {
                ops.put(j.get("n").asInt(), s);
                cuenta.update(++n);
            }
            if (fin.value() == null) {
                return;
            }
            ObjectNode f = (ObjectNode) Comun.leer(fin.value());
            if (n < f.get("total").asInt()) {
                return;
            }
            TreeMap<Integer, String> orden = new TreeMap<>();
            for (Map.Entry<Integer, String> e : ops.entries()) {
                orden.put(e.getKey(), e.getValue());
            }
            f.put("id", ctx.getCurrentKey());
            ArrayNode cs = f.putArray("cambios");
            for (String o : orden.values()) {
                ObjectNode c = (ObjectNode) Comun.leer(o);
                cs.add(c.retain("n", "op", "l", "es", "sc", "tb", "a", "d"));
            }
            out.collect(f.toString());
            long vence = ctx.timerService().currentProcessingTime() + OLVIDO;
            emitida.update(vence);
            ops.clear();
            cuenta.clear();
            fin.clear();
            ctx.timerService().registerProcessingTimeTimer(vence);
        }

        @Override
        public void onTimer(long ts, OnTimerContext ctx, Collector<String> out) throws Exception {
            if (emitida.value() == null) {
                ctx.output(ALERTAS, alerta("INCOMPLETA", ctx.getCurrentKey(), null));
            } else if (ts >= emitida.value()) {
                emitida.clear(); // el temporizador de completitud, anterior, no borra nada
            }
        }
    }

    /** Agrega a cada transaccion lo que se publica una sola vez por version de tabla. Si aun no llego, espera. */
    static final class Enriquecer extends KeyedBroadcastProcessFunction<String, String, String, String> {
        private static final ValueStateDescriptor<String> ESPERA = new ValueStateDescriptor<>("espera", String.class);

        @Override
        public void processElement(String s, ReadOnlyContext ctx, Collector<String> out) throws Exception {
            String r = unir(s, ctx.getBroadcastState(ESQUEMAS));
            if (r != null) {
                out.collect(r);
            } else {
                getRuntimeContext().getState(ESPERA).update(s);
                ctx.timerService().registerProcessingTimeTimer(ctx.timerService().currentProcessingTime() + 2 * PLAZO);
            }
        }

        @Override
        public void processBroadcastElement(String s, Context ctx, Collector<String> out) throws Exception {
            JsonNode j = Comun.leer(s);
            var todos = ctx.getBroadcastState(ESQUEMAS);
            todos.put(j.get("f").asText() + "|" + j.get("es").asText(), s);
            ctx.applyToKeyedState(ESPERA, (clave, espera) -> {
                String r = espera.value() == null ? null : unir(espera.value(), todos);
                if (r != null) {
                    out.collect(r);
                    espera.clear();
                }
            });
        }

        @Override
        public void onTimer(long ts, OnTimerContext ctx, Collector<String> out) throws Exception {
            ValueState<String> espera = getRuntimeContext().getState(ESPERA);
            if (espera.value() != null) { // el cambio nunca se retiene: sale sin esos datos y se avisa
                ctx.output(ALERTAS, alerta("ESQUEMA_AUSENTE", ctx.getCurrentKey(), null));
                out.collect(espera.value());
                espera.clear();
            }
        }

        private static String unir(String s, ReadOnlyBroadcastState<String, String> esquemas) throws Exception {
            ObjectNode t = (ObjectNode) Comun.leer(s);
            for (JsonNode c : t.get("cambios")) {
                if (c.path("es").isNull()) {
                    continue; // un truncate puede abarcar varias tablas
                }
                String e = esquemas.get(t.get("f").asText() + "|" + c.path("es").asText());
                if (e == null) {
                    return null;
                }
                JsonNode d = Comun.leer(e);
                for (String k : new String[] {"motor", "vm", "vl", "bd"}) {
                    t.set(k, d.get(k));
                }
                ((ObjectNode) c).set("pk", d.get("pk"));
            }
            return t.toString();
        }
    }

    /** Enlaza cada transaccion con la anterior de su fuente, aunque lleguen desordenadas. */
    static final class Cadena extends KeyedProcessFunction<String, String, Tuple3<String, String, String>> {
        private transient ValueState<Long> punta;
        private transient MapState<Long, Long> sueltas;
        private transient ValueState<Long> aviso;

        @Override
        public void open(OpenContext c) {
            punta = getRuntimeContext().getState(new ValueStateDescriptor<>("punta", Long.class));
            sueltas = getRuntimeContext().getMapState(new MapStateDescriptor<>("sueltas", Long.class, Long.class));
            aviso = getRuntimeContext().getState(new ValueStateDescriptor<>("aviso", Long.class));
        }

        @Override
        public void processElement(String s, Context ctx, Collector<Tuple3<String, String, String>> out) throws Exception {
            JsonNode j = Comun.leer(s);
            if (j.get("t").asText().equals("R")) {
                out.collect(alerta("HUECO_RECUPERADO", ctx.getCurrentKey(), j));
                return;
            }
            if (j.path("rec").asBoolean()) {
                return; // esta dentro de un hueco que la cadena ya salto
            }
            if (j.get("t").asText().equals("H")) {
                out.collect(alerta("HUECO_DECLARADO", ctx.getCurrentKey(), j));
            }
            if (!j.has("prev")) {
                out.collect(alerta("REENVIO_SIN_ORIGINAL", ctx.getCurrentKey(), j));
                return;
            }
            sueltas.put(j.get("prev").asLong(), j.get("p").asLong());
            long p = punta.value() == null ? Lector.INICIO : punta.value();
            while (sueltas.contains(p)) {
                long sig = sueltas.get(p);
                sueltas.remove(p);
                p = sig;
            }
            punta.update(p);
            if (!sueltas.isEmpty() && aviso.value() == null) {
                long t = ctx.timerService().currentProcessingTime() + 2 * PLAZO;
                ctx.timerService().registerProcessingTimeTimer(t);
                aviso.update(p);
            }
        }

        @Override
        public void onTimer(long ts, OnTimerContext ctx, Collector<Tuple3<String, String, String>> out) throws Exception {
            boolean quieta = punta.value().equals(aviso.value());
            aviso.clear();
            if (!sueltas.isEmpty()) {
                if (quieta) { // no avanzo en todo el plazo: falta una transaccion
                    out.collect(alerta("CADENA_ROTA", ctx.getCurrentKey(), Comun.JSON.createObjectNode().put("desde", punta.value())));
                } else {
                    ctx.timerService().registerProcessingTimeTimer(ts + 2 * PLAZO);
                    aviso.update(punta.value());
                }
            }
        }
    }

    /** Une el cambio con quien lo hizo. Lo tardio produce una correccion; nada se reescribe. */
    static final class Atribuir extends KeyedCoProcessFunction<String, String, String, Tuple3<String, String, String>> {
        private transient ValueState<String> tx;
        private transient ValueState<String> go;
        private transient ValueState<String> sinGo;

        @Override
        public void open(OpenContext c) {
            tx = getRuntimeContext().getState(new ValueStateDescriptor<>("tx", String.class));
            go = getRuntimeContext().getState(new ValueStateDescriptor<>("go", String.class));
            sinGo = getRuntimeContext().getState(new ValueStateDescriptor<>("sinGo", String.class));
        }

        @Override
        public void processElement1(String s, Context ctx, Collector<Tuple3<String, String, String>> out) throws Exception {
            JsonNode traido = Comun.leer(s).get("go"); // recuperada: su evento de GO ya vencio aqui y viene con ella
            if (traido != null) {
                emitir(s, traido.toString(), "ATRIBUIDA", out);
                go.clear();
            } else if (go.value() != null) {
                emitir(s, go.value(), "ATRIBUIDA", out);
                go.clear();
            } else {
                tx.update(s);
                ctx.timerService().registerProcessingTimeTimer(ctx.timerService().currentProcessingTime() + PLAZO);
            }
        }

        @Override
        public void processElement2(String s, Context ctx, Collector<Tuple3<String, String, String>> out) throws Exception {
            if (tx.value() != null) {
                emitir(tx.value(), s, "ATRIBUIDA", out);
                tx.clear();
            } else if (sinGo.value() != null) {
                emitir(sinGo.value(), s, "CORRECCION", out);
                sinGo.clear();
            } else {
                go.update(s);
                ctx.timerService().registerProcessingTimeTimer(ctx.timerService().currentProcessingTime() + 8 * PLAZO);
            }
        }

        @Override
        public void onTimer(long ts, OnTimerContext ctx, Collector<Tuple3<String, String, String>> out) throws Exception {
            if (tx.value() != null) {
                emitir(tx.value(), null, "SIN_GO", out);
                sinGo.update(resumen(tx.value()));
                tx.clear();
                ctx.timerService().registerProcessingTimeTimer(ctx.timerService().currentProcessingTime() + OLVIDO);
            } else if (go.value() != null) {
                ctx.output(ALERTAS, alerta("GO_SIN_CAMBIOS", ctx.getCurrentKey(), Comun.leer(go.value())));
                go.clear();
            } else {
                sinGo.clear();
            }
        }

        private static void emitir(String t, String g, String estado, Collector<Tuple3<String, String, String>> out) {
            ObjectNode o = (ObjectNode) Comun.leer(t);
            o.remove("go");
            o.put("estado", estado);
            if (g != null) {
                JsonNode j = Comun.leer(g);
                o.set("usuario", j.get("usuario"));
                o.set("empresa", j.get("empresa"));
                o.set("sql", j.get("sql"));
            }
            out.collect(Tuple3.of(Comun.AUDITORIA, o.get("id").asText(), o.toString()));
        }
    }

    static final class Traducir extends ProcessFunction<String, Tuple3<String, String, String>> {
        @Override
        public void processElement(String s, Context ctx, Collector<Tuple3<String, String, String>> out) {
            JsonNode t = Comun.leer(s);
            Traductor.Resultado r = Traductor.traducir(t);
            if (r.alerta() != null) {
                out.collect(alerta(r.alerta(), t.get("id").asText(), null));
            }
            r.pagos().forEach(p -> out.collect(Tuple3.of(Comun.PAGOS, p.get("credito").asText(), p.toString())));
        }
    }

    private JobConciliacion() { }
}
