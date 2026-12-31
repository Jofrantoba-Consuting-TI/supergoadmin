package com.jofrantoba.go.cp.proceso;

import com.jofrantoba.go.contracts.dto.Concesion;

/** Resultado de EmitirConcesion: el token opaco (para la app) y la concesion emitida. */
public record ResultadoEmision(String tokenOpaco, Concesion concesion) {
}
