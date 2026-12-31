package com.jofrantoba.go.adaptador.observabilidad;

import com.jofrantoba.go.contracts.dto.EventoTelemetria;
import com.jofrantoba.go.contracts.puerto.PublicadorTelemetria;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.logs.Logger;
import io.opentelemetry.api.logs.LogRecordBuilder;
import io.opentelemetry.api.logs.Severity;
import io.opentelemetry.context.Context;

/**
 * Adaptador Control-Out de {@link PublicadorTelemetria} sobre <b>OpenTelemetry</b> (ADR-019): mapea
 * un {@link EventoTelemetria} a un <b>LogRecord OTLP</b> con la convención semántica {@code go.*} y
 * el <b>contexto de traza actual</b> (para correlacionar por {@code trace_id}). Usa solo la
 * <b>API</b> de OTel; el SDK/exportador se cablea en la composición raíz (OTLP sobre TLS 1.3 → Collector).
 *
 * <p><b>No-fuga de secretos (D2):</b> el adaptador solo lee los campos seguros de
 * {@link EventoTelemetria}; no hay ruta por la que un secreto llegue a la señal.
 */
public final class PublicadorTelemetriaOtel implements PublicadorTelemetria {

    static final AttributeKey<String> EMPRESA = AttributeKey.stringKey("go.empresa");
    static final AttributeKey<String> ROL = AttributeKey.stringKey("go.rol");
    static final AttributeKey<String> OPERACION = AttributeKey.stringKey("go.operacion");
    static final AttributeKey<String> RESULTADO = AttributeKey.stringKey("go.resultado");
    static final AttributeKey<String> MOTOR = AttributeKey.stringKey("go.motor");
    static final AttributeKey<Long> LATENCIA = AttributeKey.longKey("go.latencia_ms");

    private final Logger logger;

    public PublicadorTelemetriaOtel(Logger logger) {
        this.logger = logger;
    }

    @Override
    public void publicar(EventoTelemetria e) {
        LogRecordBuilder b = logger.logRecordBuilder()
                .setContext(Context.current()) // correlación: trace_id/span_id del span activo
                .setSeverity(severidad(e))
                .setBody("go." + e.operacion().atributo() + " " + e.resultado().atributo())
                .setAttribute(EMPRESA, e.empresa())
                .setAttribute(OPERACION, e.operacion().atributo())
                .setAttribute(RESULTADO, e.resultado().atributo())
                .setAttribute(LATENCIA, e.latenciaMillis());
        if (e.rol() != null) {
            b.setAttribute(ROL, e.rol());
        }
        if (e.motor() != null) {
            b.setAttribute(MOTOR, e.motor());
        }
        b.emit();
    }

    private static Severity severidad(EventoTelemetria e) {
        return switch (e.resultado()) {
            case OK -> Severity.INFO;
            case DENEGADO -> Severity.WARN;
            case FAIL_CLOSED -> Severity.ERROR;
        };
    }
}
