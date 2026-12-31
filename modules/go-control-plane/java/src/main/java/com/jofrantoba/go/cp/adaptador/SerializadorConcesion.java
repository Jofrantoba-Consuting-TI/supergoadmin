package com.jofrantoba.go.cp.adaptador;

import com.jofrantoba.go.contracts.dto.Concesion;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

/** Serializacion minimal de Concesion (sin dependencias). Campos separados por US (0x1F). */
final class SerializadorConcesion {

    private static final String SEP = "\u001f";

    private SerializadorConcesion() {
    }

    static byte[] aBytes(Concesion c) {
        String s = String.join(SEP,
                c.idConcesion(), c.empresa(), c.rol(), c.usuarioFinal(),
                Long.toString(c.emitidaEn().toEpochMilli()),
                Long.toString(c.expiraEn().toEpochMilli()), c.fuente());
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static Concesion deBytes(byte[] b) {
        String[] p = new String(b, StandardCharsets.UTF_8).split(SEP, -1);
        return new Concesion(p[0], p[1], p[2], p[3],
                Instant.ofEpochMilli(Long.parseLong(p[4])),
                Instant.ofEpochMilli(Long.parseLong(p[5])), p[6]);
    }
}
