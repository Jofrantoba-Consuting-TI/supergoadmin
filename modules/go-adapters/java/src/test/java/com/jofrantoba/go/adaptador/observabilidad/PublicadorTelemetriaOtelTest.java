package com.jofrantoba.go.adaptador.observabilidad;

import com.jofrantoba.go.contracts.dto.EventoTelemetria;
import com.jofrantoba.go.contracts.dto.Operacion;
import com.jofrantoba.go.contracts.dto.RedactorTelemetria;
import com.jofrantoba.go.contracts.dto.Resultado;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.logs.Logger;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import io.opentelemetry.sdk.testing.exporter.InMemoryLogRecordExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Prueba el adaptador OTel del flujo rector (ADR-019): atributos {@code go.*}, severidad,
 * correlación por {@code trace_id} y —lo central— que <b>ningún secreto</b> llega a la señal.
 */
class PublicadorTelemetriaOtelTest {

    private static final String SECRETO = "hunter2-NO-DEBE-APARECER";

    private InMemoryLogRecordExporter exporter;
    private Logger logger;

    private PublicadorTelemetriaOtel nuevo() {
        exporter = InMemoryLogRecordExporter.create();
        SdkLoggerProvider lp = SdkLoggerProvider.builder()
                .addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter))
                .build();
        logger = lp.get("go-test");
        return new PublicadorTelemetriaOtel(logger);
    }

    @Test
    void emite_atributos_go_y_severidad() {
        PublicadorTelemetriaOtel pub = nuevo();
        pub.publicar(new EventoTelemetria("empresa-a", "lectura",
                Operacion.EMITIR_CREDENCIAL, Resultado.OK, "POSTGRESQL", 12));

        LogRecordData r = exporter.getFinishedLogRecordItems().get(0);
        assertEquals("empresa-a", r.getAttributes().get(AttributeKey.stringKey("go.empresa")));
        assertEquals("lectura", r.getAttributes().get(AttributeKey.stringKey("go.rol")));
        assertEquals("emitir_credencial", r.getAttributes().get(AttributeKey.stringKey("go.operacion")));
        assertEquals("ok", r.getAttributes().get(AttributeKey.stringKey("go.resultado")));
        assertEquals("POSTGRESQL", r.getAttributes().get(AttributeKey.stringKey("go.motor")));
        assertEquals(12L, r.getAttributes().get(AttributeKey.longKey("go.latencia_ms")));
        assertEquals(Severity.INFO, r.getSeverity());
    }

    @Test
    void fail_closed_es_error() {
        PublicadorTelemetriaOtel pub = nuevo();
        pub.publicar(new EventoTelemetria("empresa-a", "lectura",
                Operacion.RESOLVER_CONCESION, Resultado.FAIL_CLOSED, null, 3));
        assertEquals(Severity.ERROR, exporter.getFinishedLogRecordItems().get(0).getSeverity());
    }

    @Test
    void correlaciona_con_el_trace_id_del_span_activo() {
        PublicadorTelemetriaOtel pub = nuevo();
        SdkTracerProvider tp = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(InMemorySpanExporter.create()))
                .build();
        Tracer tracer = tp.get("go-test");
        Span span = tracer.spanBuilder("flujo-rector").startSpan();
        String traceId;
        try (Scope s = span.makeCurrent()) {
            traceId = span.getSpanContext().getTraceId();
            pub.publicar(new EventoTelemetria("empresa-a", "lectura",
                    Operacion.ABRIR_POOL, Resultado.OK, "MYSQL", 8));
        } finally {
            span.end();
        }
        LogRecordData r = exporter.getFinishedLogRecordItems().get(0);
        assertTrue(r.getSpanContext().isValid(), "el log debe portar contexto de traza");
        assertEquals(traceId, r.getSpanContext().getTraceId(), "mismo trace_id que el span rector");
    }

    @Test
    void ningun_secreto_llega_a_la_senal() {
        PublicadorTelemetriaOtel pub = nuevo();
        // El tipo EventoTelemetria no tiene campo para secretos: aunque un dev tuviera el secreto
        // en mano, no hay ruta para colarlo. Emitimos y barremos todo el registro.
        pub.publicar(new EventoTelemetria("empresa-a", "lectura",
                Operacion.PROPAGAR_IDENTIDAD, Resultado.OK, "SQLSERVER", 5));

        LogRecordData r = exporter.getFinishedLogRecordItems().get(0);
        StringBuilder todo = new StringBuilder(String.valueOf(r.getBodyValue()));
        r.getAttributes().forEach((k, v) -> {
            todo.append('|').append(k.getKey()).append('=').append(v);
            // toda clave emitida debe estar en la allow-list go.*
            assertTrue(RedactorTelemetria.permitida(k.getKey()),
                    "clave fuera de la allow-list: " + k.getKey());
        });
        String volcado = todo.toString().toLowerCase();
        for (String prohibido : new String[] {SECRETO.toLowerCase(), "password", "secret", "token", "jdbc:"}) {
            assertFalse(volcado.contains(prohibido), "la señal no debe contener: " + prohibido);
        }
    }

    @Test
    void redactor_descarta_lo_no_permitido() {
        Map<String, String> crudo = new java.util.LinkedHashMap<>();
        crudo.put("go.empresa", "empresa-a");
        crudo.put("password", SECRETO);         // debe caer
        crudo.put("token", "abc.def.ghi");      // debe caer
        crudo.put("go.credencial", "x");        // no está en la allow-list → cae

        Map<String, String> limpio = RedactorTelemetria.sanear(crudo);
        assertEquals(Map.of("go.empresa", "empresa-a"), limpio);
    }
}
