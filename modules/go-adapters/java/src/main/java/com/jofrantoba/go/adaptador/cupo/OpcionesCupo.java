package com.jofrantoba.go.adaptador.cupo;

import java.time.Duration;

/**
 * Participación de un pool en el cupo.
 *
 * @param control  contador compartido de cada base
 * @param espera   cuánto espera una petición a que haya lugar antes de fallar con
 *                 {@link CupoAgotadoException}
 * @param servidor contador de cada servidor, que suma las bases de todas las empresas; {@code null} = sin ese límite
 */
public record OpcionesCupo(ControlCupos control, Duration espera, ControlCupos servidor) {

    public OpcionesCupo(ControlCupos control, Duration espera) {
        this(control, espera, null);
    }

    /** Espera hasta 5 s: da tiempo a que otra réplica ceda una conexión. */
    public static OpcionesCupo porDefecto(ControlCupos control) {
        return new OpcionesCupo(control, Duration.ofSeconds(5));
    }

    /**
     * Agrega un límite por servidor de BD: cada conexión ocupa un lugar en su base y otro en su servidor. Con
     * {@link LimitesDefinidos} puede ser el mismo control de las bases.
     */
    public OpcionesCupo conLimitePorServidor(ControlCupos servidor) {
        return new OpcionesCupo(control, espera, servidor);
    }
}
