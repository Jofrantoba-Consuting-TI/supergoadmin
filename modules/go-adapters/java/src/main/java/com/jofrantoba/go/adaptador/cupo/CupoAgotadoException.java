package com.jofrantoba.go.adaptador.cupo;

import com.jofrantoba.go.contracts.dto.Fuentes;
import com.jofrantoba.go.contracts.puerto.CupoAgotado;

/** El cupo de la fuente, o el de su servidor, siguió lleno durante toda la espera: no se concede conexión (fail-closed). */
public final class CupoAgotadoException extends RuntimeException implements CupoAgotado {
    /** @param ambito la empresa, el {@link Fuentes#ambitoCupo} si no es su fuente principal, o el {@link Fuentes#ambitoServidor} */
    public CupoAgotadoException(String ambito, Throwable causa) {
        super(Fuentes.deAmbitoServidor(ambito)
                .map(s -> "cupo de conexiones agotado para el servidor " + s[1] + ":" + s[2])
                .orElseGet(() -> mensaje(Fuentes.deAmbitoCupo(ambito))), causa);
    }

    private static String mensaje(String[] de) {
        return "cupo de conexiones agotado para la empresa " + de[0]
                + (Fuentes.PRINCIPAL.equals(de[1]) ? "" : ", fuente " + de[1]);
    }
}
