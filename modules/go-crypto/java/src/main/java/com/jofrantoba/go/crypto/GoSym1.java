package com.jofrantoba.go.crypto;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import java.security.SecureRandom;
import java.util.Base64;

/**
 * Perfil criptografico GO-SYM-1 (subconjunto de INC-01).
 * <ul>
 *   <li>{@link #seal}/{@link #open}: AES-256-GCM, tag de 128 bits.
 *       Salida de {@code seal} = {@code ciphertext || tag(16)} (formato canonico de GO).</li>
 *   <li>{@link #blindIndex}: HMAC-SHA-256 (indice ciego, deterministico).</li>
 * </ul>
 * Debe producir exactamente los mismos bytes que la implementacion .NET (paridad).
 */
public final class GoSym1 {

    private static final int TAG_BITS = 128;
    private static final int NONCE_BYTES = 12;
    private static final String PREFIJO = "v1";
    private static final SecureRandom RNG = new SecureRandom();
    private static final Base64.Encoder B64U = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64UD = Base64.getUrlDecoder();

    private GoSym1() {
    }

    public static byte[] seal(byte[] key32, byte[] nonce12, byte[] aad, byte[] plaintext) {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key32, "AES"),
                    new GCMParameterSpec(TAG_BITS, nonce12));
            if (aad != null && aad.length > 0) {
                c.updateAAD(aad);
            }
            return c.doFinal(plaintext); // JCE devuelve ciphertext||tag
        } catch (Exception e) {
            throw new IllegalStateException("GO-SYM-1 seal fallo", e);
        }
    }

    public static byte[] open(byte[] key32, byte[] nonce12, byte[] aad, byte[] sealed) {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key32, "AES"),
                    new GCMParameterSpec(TAG_BITS, nonce12));
            if (aad != null && aad.length > 0) {
                c.updateAAD(aad);
            }
            return c.doFinal(sealed);
        } catch (Exception e) {
            throw new IllegalStateException("GO-SYM-1 open fallo", e);
        }
    }

    // --- Formato de sobre (ADR-015): v1.<kid>.<nonce_b64url>.<ciphertag_b64url> ---

    /** Sella en el sobre versionado de GO con un nonce aleatorio. {@code kid} identifica la llave. */
    public static String sellarSobre(String kid, byte[] key32, byte[] aad, byte[] plaintext) {
        byte[] nonce = new byte[NONCE_BYTES];
        RNG.nextBytes(nonce);
        return sellarSobreConNonce(kid, key32, nonce, aad, plaintext);
    }

    /** Variante determinista (nonce explícito): para vectores de prueba. No reutilizar nonce por llave. */
    public static String sellarSobreConNonce(String kid, byte[] key32, byte[] nonce12, byte[] aad, byte[] plaintext) {
        if (kid == null || kid.isEmpty() || kid.indexOf('.') >= 0) {
            throw new IllegalArgumentException("kid inválido (no vacío, sin '.')");
        }
        byte[] ct = seal(key32, nonce12, aad, plaintext);
        return PREFIJO + "." + kid + "." + B64U.encodeToString(nonce12) + "." + B64U.encodeToString(ct);
    }

    /** Abre un sobre {@code v1.<kid>.<nonce>.<ct>}. El llamador resuelve la llave por {@link #kidDe}. */
    public static byte[] abrirSobre(String sobre, byte[] key32, byte[] aad) {
        String[] p = sobre.split("\\.", -1);
        if (p.length != 4 || !PREFIJO.equals(p[0]) || p[1].isEmpty()) {
            throw new IllegalArgumentException("sobre GO-SYM-1 malformado");
        }
        byte[] nonce = B64UD.decode(p[2]);
        byte[] ct = B64UD.decode(p[3]);
        return open(key32, nonce, aad, ct);
    }

    /** Extrae el {@code kid} del sobre (para elegir la llave antes de abrir). */
    public static String kidDe(String sobre) {
        String[] p = sobre.split("\\.", -1);
        if (p.length != 4 || !PREFIJO.equals(p[0]) || p[1].isEmpty()) {
            throw new IllegalArgumentException("sobre GO-SYM-1 malformado");
        }
        return p[1];
    }

    public static byte[] blindIndex(byte[] key, byte[] input) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key, "HmacSHA256"));
            return m.doFinal(input);
        } catch (Exception e) {
            throw new IllegalStateException("GO-SYM-1 blindIndex fallo", e);
        }
    }

    // --- utilidades hex (compartidas por pruebas) ---

    public static byte[] fromHex(String hex) {
        int n = hex.length();
        byte[] out = new byte[n / 2];
        for (int i = 0; i < n; i += 2) {
            out[i / 2] = (byte) Integer.parseInt(hex.substring(i, i + 2), 16);
        }
        return out;
    }

    public static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 0xF, 16));
            sb.append(Character.forDigit(x & 0xF, 16));
        }
        return sb.toString();
    }
}
