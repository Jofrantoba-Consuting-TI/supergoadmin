package com.jofrantoba.go.contracts.dto;

/**
 * Evento de <b>telemetría operacional</b> del flujo rector (ADR-019). Es el DTO que viaja a los
 * logs/métricas OpenTelemetry, <b>distinto</b> del {@link EventoAuditoria} (que es tamper-evident y
 * va al SIEM/WORM): este describe <i>cómo se comportó</i> el sistema, no <i>quién hizo qué</i>.
 *
 * <p><b>No-fuga de secretos por construcción (ADR-019 · D2):</b> este record <b>no tiene ningún
 * campo</b> para credenciales, token, llaves ni connection string. La única forma de emitir
 * telemetría es con estos campos seguros (allow-list tipada); un secreto no cabe. {@code usuarioFinal}
 * es PII y <b>no</b> aparece aquí: su hogar es la auditoría (D4).
 *
 * @param empresa        tenant (atributo {@code go.empresa})
 * @param rol            rol concedido ({@code go.rol})
 * @param operacion      operación del flujo rector ({@code go.operacion})
 * @param resultado      desenlace ({@code go.resultado})
 * @param motor          motor de BD, si aplica ({@code go.motor}); puede ser {@code null}
 * @param latenciaMillis latencia de la operación en ms ({@code go.latencia_ms})
 */
public record EventoTelemetria(
        String empresa,
        String rol,
        Operacion operacion,
        Resultado resultado,
        String motor,
        long latenciaMillis) {

    public EventoTelemetria {
        if (operacion == null || resultado == null) {
            throw new IllegalArgumentException("operacion y resultado son obligatorios");
        }
    }
}
