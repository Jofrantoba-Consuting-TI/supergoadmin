package com.jofrantoba.go.adaptador.valkey;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.Fuentes;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

/**
 * Empaqueta/serializa una concesión cifrada para Valkey. El valor almacenado es
 * {@code [nonce(12)][aadLen(2)][aad][ciphertext]}; el texto plano serializa los
 * campos de {@link Concesion} con separador US (0x1F). Sin dependencias externas.
 */
final class MarcoConcesion {

    private static final String SEP = "\u001f";

    private MarcoConcesion() {
    }

    static byte[] serializar(Concesion c) {
        String s = String.join(SEP,
                c.idConcesion(), c.empresa(), c.rol(), c.usuarioFinal(),
                Long.toString(c.emitidaEn().toEpochMilli()),
                Long.toString(c.expiraEn().toEpochMilli()));
        if (!Fuentes.PRINCIPAL.equals(c.fuente())) { // sin ella, el formato es el de siempre
            s += SEP + c.fuente();
        }
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static Concesion deserializar(byte[] b) {
        String[] p = new String(b, StandardCharsets.UTF_8).split(SEP, -1);
        return new Concesion(p[0], p[1], p[2], p[3],
                Instant.ofEpochMilli(Long.parseLong(p[4])),
                Instant.ofEpochMilli(Long.parseLong(p[5])), p.length > 6 ? p[6] : Fuentes.PRINCIPAL);
    }

    static byte[] empaquetar(byte[] nonce, byte[] aad, byte[] ciphertext) {
        ByteBuffer buf = ByteBuffer.allocate(nonce.length + 2 + aad.length + ciphertext.length);
        buf.put(nonce);
        buf.putShort((short) aad.length);
        buf.put(aad);
        buf.put(ciphertext);
        return buf.array();
    }

    record Desempaquetado(byte[] nonce, byte[] aad, byte[] ciphertext) {
    }

    static Desempaquetado desempaquetar(byte[] raw) {
        ByteBuffer buf = ByteBuffer.wrap(raw);
        byte[] nonce = new byte[12];
        buf.get(nonce);
        int aadLen = buf.getShort() & 0xFFFF;
        byte[] aad = new byte[aadLen];
        buf.get(aad);
        byte[] ct = new byte[buf.remaining()];
        buf.get(ct);
        return new Desempaquetado(nonce, aad, ct);
    }
}
