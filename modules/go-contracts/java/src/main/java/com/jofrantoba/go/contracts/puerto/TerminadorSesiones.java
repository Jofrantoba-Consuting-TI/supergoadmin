package com.jofrantoba.go.contracts.puerto;

import com.jofrantoba.go.contracts.dto.Descriptor;

/**
 * Puerto: corta en el motor de BD las sesiones de un usuario. Es la última línea contra las
 * conexiones huérfanas: revocar o borrar un usuario no siempre cierra sus sesiones abiertas.
 */
public interface TerminadorSesiones {

    /** Impide nuevos accesos del usuario y termina sus sesiones. Devuelve cuántas quedan vivas. */
    int terminar(Descriptor descriptor, String usuario);

    /** Sesiones abiertas del usuario. */
    int contar(Descriptor descriptor, String usuario);

    /**
     * Como {@link #contar}, pero nunca de menos: suma las sesiones que ya no se pueden atribuir a nadie y podrían ser
     * suyas (en PostgreSQL, las de un usuario borrado).
     */
    default int contarPosibles(Descriptor descriptor, String usuario) {
        return contar(descriptor, usuario);
    }

    /**
     * Termina las sesiones <b>de este pool</b> cuyo usuario ya no existe. Devuelve cuántas encontró. Reconoce las suyas
     * por su {@link com.jofrantoba.go.contracts.dto.Fuentes#marcaSesion}: las ajenas a GO, o sin marca, no se tocan.
     */
    int terminarHuerfanas(Descriptor descriptor);
}
