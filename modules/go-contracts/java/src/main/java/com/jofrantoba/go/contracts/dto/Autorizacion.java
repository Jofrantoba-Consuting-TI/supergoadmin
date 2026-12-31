package com.jofrantoba.go.contracts.dto;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;

/**
 * Respuesta del plano de control para un {@link AmbitoAcceso}. No contiene secretos.
 *
 * @param concesion       nombre de la concesión aprobada que la respalda
 * @param workload        quién comprobó el plano de control que es la aplicación: {@code tiendapay/pagos-api}
 * @param fuente          base de la empresa que atiende el servicio en este entorno
 * @param operaciones     lo que permite la política
 * @param concesionExpira ninguna sesión dura más
 * @param vigencia        cuánto sirve esta respuesta sin volver a preguntar; no se extiende si el plano de control no responde
 */
public record Autorizacion(String concesion, String workload, String entorno, String fuente, Set<String> operaciones,
                           int versionPolitica, Instant concesionExpira, Duration vigencia) {

    public Autorizacion {
        operaciones = Set.copyOf(operaciones);
    }
}
