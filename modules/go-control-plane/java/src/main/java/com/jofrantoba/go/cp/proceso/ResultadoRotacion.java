package com.jofrantoba.go.cp.proceso;

import java.util.List;

/**
 * Acta de una rotación.
 *
 * @param generacion generación nueva
 * @param previas    conexiones de generaciones anteriores al empezar
 * @param forzadas   las que hubo que cortar porque no drenaron a tiempo
 * @param huerfanas  sesiones sin usuario encontradas y cortadas en la BD
 * @param restantes  conexiones anteriores que siguen vivas o sin comprobar
 * @param errores    fallos al cortar, revocar o comprobar
 */
public record ResultadoRotacion(
        long generacion, int previas, int forzadas, int huerfanas, int restantes, List<String> errores) {

    /** Solo es completa si no queda nada anterior y todo se pudo comprobar. */
    public boolean completa() {
        return restantes == 0 && errores.isEmpty();
    }

    /** Sin fallos, pero con conexiones anteriores que aún no se devuelven (rotación sin forzar). */
    public boolean enDrenaje() {
        return restantes > 0 && errores.isEmpty();
    }
}
