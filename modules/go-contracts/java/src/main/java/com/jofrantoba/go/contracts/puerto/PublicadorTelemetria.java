package com.jofrantoba.go.contracts.puerto;

import com.jofrantoba.go.contracts.dto.EventoTelemetria;
import com.jofrantoba.go.contracts.dto.Operacion;
import com.jofrantoba.go.contracts.dto.Resultado;

/**
 * Puerto: publica un {@link EventoTelemetria} del flujo rector hacia la telemetría
 * (OpenTelemetry). Lo implementa un adaptador Control-Out (OTLP); el núcleo no conoce OTel.
 * Separado de {@code PublicadorAuditoria} (ADR-019 · D1).
 */
public interface PublicadorTelemetria {

    void publicar(EventoTelemetria evento);

    /**
     * Publica una operación ya terminada. Si falla, no se propaga: medir no puede cortar el acceso a la BD.
     *
     * @param inicio el de {@link System#nanoTime()} al empezar
     */
    default void anotar(String empresa, String rol, Operacion operacion, Resultado resultado, String motor, long inicio) {
        try {
            publicar(new EventoTelemetria(empresa, rol, operacion, resultado, motor, (System.nanoTime() - inicio) / 1_000_000));
        } catch (RuntimeException e) {
            // se pierde el evento, no la operación
        }
    }
}
