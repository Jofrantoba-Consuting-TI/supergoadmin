package com.jofrantoba.go.adaptador.cupo;

import com.jofrantoba.go.contracts.dto.Descriptor;


/**
 * Sesión de BD que ocupa un permiso: con qué usuario y en qué base. Viaja a Valkey como texto, igual en Java y .NET.
 *
 * @param abierta {@code false} mientras se está abriendo
 */
public record SesionBd(boolean abierta, String usuario, String empresa, String fuente, String rol, String destino) {

    private static final String SEP = "\u001f";

    static SesionBd de(String usuario, Descriptor d) {
        return new SesionBd(false, usuario, d.empresa(), d.fuente(), d.rol(), d.destino());
    }

    SesionBd yaAbierta() {
        return new SesionBd(true, usuario, empresa, fuente, rol, destino);
    }

    /**
     * Como se anota en Valkey: la sesión y, al final, el participante que la abrió (P0-02), para que el conciliador
     * sepa a quién relevar. Quien lea solo los seis primeros campos la entiende igual.
     */
    String texto(String participante) {
        return String.join(SEP, abierta ? "o" : "a", usuario, empresa, fuente, rol, destino, participante);
    }

    static SesionBd deTexto(String s) {
        String[] p = s.split(SEP, -1);
        return new SesionBd(p[0].equals("o"), p[1], p[2], p[3], p[4], p[5]);
    }

    /** El participante anotado con la sesión; vacío si la anotó una versión anterior, que no lo guardaba. */
    static String participanteDe(String s) {
        String[] p = s.split(SEP, -1);
        return p.length > 6 ? p[6] : "";
    }
}
