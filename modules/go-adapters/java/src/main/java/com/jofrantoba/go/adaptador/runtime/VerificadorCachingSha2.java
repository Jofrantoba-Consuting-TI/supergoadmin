package com.jofrantoba.go.adaptador.runtime;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Calcula el verificador del plugin <b>caching_sha2_password</b> de MySQL 8 a partir de una contraseña generada por el
 * runtime. Lo que viaja al motor (y queda en {@code mysql.user.authentication_string}) es el verificador, nunca la
 * contraseña en claro: base de la propiedad <i>runtime-owned</i> del secreto (P0-04).
 *
 * <p>El formato, según WL#9591 y la documentación de Percona, es
 * {@code $A$005$<sal(20 bytes)><hash(43 chars)>}, donde {@code 005} son las iteraciones ÷ 1000 (5000 por defecto) y el
 * hash es la salida del algoritmo <i>SHA-256 crypt</i> de Ulrich Drepper (el mismo de {@code $5$} en {@code /etc/shadow}),
 * salvo que MySQL usa una sal de 20 bytes en vez de 16. Como la sal puede tener bytes no imprimibles, la sentencia la
 * entrega como literal hexadecimal: {@code IDENTIFIED WITH caching_sha2_password AS 0x...}.
 */
final class VerificadorCachingSha2 {

    static final int ITERACIONES = 5000;
    private static final int SAL_CHARS = 20;
    /** Alfabeto base64 de crypt: {@code ./0-9A-Za-z}. */
    private static final char[] B64 =
            "./0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz".toCharArray();
    private static final java.security.SecureRandom RNG = new java.security.SecureRandom();

    private VerificadorCachingSha2() {
    }

    /** Devuelve el literal hexadecimal (sin {@code 0x}) del verificador, listo para {@code AS 0x<...>}. */
    static String hex(char[] password, byte[] sal) {
        byte[] clave = new String(password).getBytes(StandardCharsets.UTF_8);
        byte[] hash = sha256crypt(clave, sal, ITERACIONES);
        byte[] prefijo = ("$A$005$").getBytes(StandardCharsets.US_ASCII);
        byte[] texto = hash; // 43 ASCII chars
        byte[] todo = new byte[prefijo.length + sal.length + texto.length];
        System.arraycopy(prefijo, 0, todo, 0, prefijo.length);
        System.arraycopy(sal, 0, todo, prefijo.length, sal.length);
        System.arraycopy(texto, 0, todo, prefijo.length + sal.length, texto.length);
        StringBuilder sb = new StringBuilder(todo.length * 2);
        for (byte b : todo) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    /**
     * Sal de 20 <b>caracteres imprimibles</b> del alfabeto crypt. MySQL trata la sal como texto; una sal con bytes no
     * imprimibles (NUL, {@code $}, ≥0x80) hace que el motor calcule un hash distinto y rechace la credencial.
     */
    static byte[] sal() {
        byte[] s = new byte[SAL_CHARS];
        for (int i = 0; i < SAL_CHARS; i++) {
            s[i] = (byte) B64[RNG.nextInt(B64.length)];
        }
        return s;
    }

    /**
     * SHA-256 crypt (Drepper). Devuelve los 43 caracteres base64 del hash (sin prefijo ni sal). No trunca la sal: MySQL
     * usa 20 bytes.
     */
    static byte[] sha256crypt(byte[] P, byte[] S, int rondas) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            MessageDigest alt = MessageDigest.getInstance("SHA-256");
            // digest B = SHA256(P || S || P)
            alt.update(P);
            alt.update(S);
            alt.update(P);
            byte[] B = alt.digest();
            // digest A
            md.update(P);
            md.update(S);
            for (int i = P.length; i > 0; i -= 32) {
                md.update(B, 0, Math.min(32, i));
            }
            for (int i = P.length; i > 0; i >>= 1) {
                if ((i & 1) != 0) {
                    md.update(B, 0, 32);
                } else {
                    md.update(P);
                }
            }
            byte[] A = md.digest();
            // DP: SHA256(P repetido len(P) veces), estirado a len(P)
            alt.reset();
            for (int i = 0; i < P.length; i++) {
                alt.update(P);
            }
            byte[] dpTmp = alt.digest();
            byte[] DP = estirar(dpTmp, P.length);
            // DS: SHA256(S repetido 16 + A[0] veces), estirado a len(S)
            alt.reset();
            int veces = 16 + (A[0] & 0xFF);
            for (int i = 0; i < veces; i++) {
                alt.update(S);
            }
            byte[] dsTmp = alt.digest();
            byte[] DS = estirar(dsTmp, S.length);
            // bucle de rondas
            byte[] C = A;
            for (int r = 0; r < rondas; r++) {
                md.reset();
                if ((r & 1) != 0) {
                    md.update(DP);
                } else {
                    md.update(C);
                }
                if (r % 3 != 0) {
                    md.update(DS);
                }
                if (r % 7 != 0) {
                    md.update(DP);
                }
                if ((r & 1) != 0) {
                    md.update(C);
                } else {
                    md.update(DP);
                }
                C = md.digest();
            }
            return base64(C);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("no hay SHA-256 para caching_sha2_password", e);
        }
    }

    private static byte[] estirar(byte[] plantilla, int largo) {
        byte[] out = new byte[largo];
        for (int i = 0; i < largo; i++) {
            out[i] = plantilla[i % plantilla.length];
        }
        return out;
    }

    /** Codificación base64 de crypt para SHA-256: 10 grupos de 3 bytes (4 chars) + 1 grupo final (2 bytes, 3 chars). */
    private static byte[] base64(byte[] c) {
        StringBuilder sb = new StringBuilder(43);
        tres(sb, c[0], c[10], c[20], 4);
        tres(sb, c[21], c[1], c[11], 4);
        tres(sb, c[12], c[22], c[2], 4);
        tres(sb, c[3], c[13], c[23], 4);
        tres(sb, c[24], c[4], c[14], 4);
        tres(sb, c[15], c[25], c[5], 4);
        tres(sb, c[6], c[16], c[26], 4);
        tres(sb, c[27], c[7], c[17], 4);
        tres(sb, c[18], c[28], c[8], 4);
        tres(sb, c[9], c[19], c[29], 4);
        tres(sb, (byte) 0, c[31], c[30], 3);
        return sb.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static void tres(StringBuilder sb, byte b2, byte b1, byte b0, int n) {
        int w = ((b2 & 0xFF) << 16) | ((b1 & 0xFF) << 8) | (b0 & 0xFF);
        for (int i = 0; i < n; i++) {
            sb.append(B64[w & 0x3F]);
            w >>= 6;
        }
    }
}
