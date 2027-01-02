package com.jofrantoba.go.adaptador.runtime;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * Calcula los verificadores de contraseña de Oracle para usarlos con {@code IDENTIFIED BY VALUES '...'}, de modo que la
 * contraseña en claro <b>no</b> viaje al motor (P0-04). Arma el {@code SPARE4} con ambos verificadores (11g y 12c),
 * {@code S:<...>;T:<...>}, para que la instancia acepte la credencial sea cual sea su {@code SQLNET.ALLOWED_LOGON_VERSION}.
 *
 * <ul>
 *   <li><b>11g</b> {@code S:} = {@code SHA1(claveUtf8 || sal10)}, 40 hex de hash + 20 hex de sal.</li>
 *   <li><b>12c</b> {@code T:} = {@code SHA512( PBKDF2-HMAC-SHA512(claveUtf8, sal16 || "AUTH_PBKDF2_SPEEDY_KEY", 4096, 64) || sal16 )},
 *       128 hex + 32 hex de sal.</li>
 * </ul>
 *
 * <p><b>Aviso:</b> el algoritmo del verificador 12c {@code T:} no está documentado por Oracle; esta implementación sigue el
 * análisis público y está <b>pendiente de certificar contra una instancia real</b> (equipo de 32 GB). Si una versión/parche
 * concreto difiere, el login 12c fallaría de forma segura (cerrado) y quedaría el verificador 11g como respaldo.
 */
final class VerificadorOracle {

    private static final SecureRandom RNG = new SecureRandom();
    private static final byte[] SUFIJO_PBKDF2 = "AUTH_PBKDF2_SPEEDY_KEY".getBytes(StandardCharsets.US_ASCII);
    private static final int ITERACIONES_12C = 4096;

    private VerificadorOracle() {
    }

    /** {@code S:...;T:...} para {@code IDENTIFIED BY VALUES}. */
    static String spare4(char[] password) {
        return verificador11g(password) + ";" + verificador12c(password);
    }

    static String verificador11g(char[] password) {
        try {
            byte[] sal = new byte[10];
            RNG.nextBytes(sal);
            byte[] clave = new String(password).getBytes(StandardCharsets.UTF_8);
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1"); // nosemgrep: java.lang.security.audit.crypto.use-of-sha1.use-of-sha1 -- lo exige el formato del verificador Oracle 11g (S:); el 12c (T:) usa PBKDF2-SHA512
            sha1.update(clave);
            sha1.update(sal);
            byte[] h = sha1.digest(); // 20 bytes
            return "S:" + hex(h) + hex(sal);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("no hay SHA-1 para el verificador 11g de Oracle", e);
        }
    }

    static String verificador12c(char[] password) {
        try {
            byte[] sal = new byte[16];
            RNG.nextBytes(sal);
            byte[] salMasSufijo = new byte[sal.length + SUFIJO_PBKDF2.length];
            System.arraycopy(sal, 0, salMasSufijo, 0, sal.length);
            System.arraycopy(SUFIJO_PBKDF2, 0, salMasSufijo, sal.length, SUFIJO_PBKDF2.length);
            byte[] derivada;
            PBEKeySpec spec = new PBEKeySpec(password, salMasSufijo, ITERACIONES_12C, 512);
            try {
                derivada = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512").generateSecret(spec).getEncoded();
            } finally {
                spec.clearPassword();
            }
            MessageDigest sha512 = MessageDigest.getInstance("SHA-512");
            sha512.update(derivada);
            sha512.update(sal);
            byte[] verificador = sha512.digest(); // 64 bytes
            return "T:" + hex(verificador) + hex(sal);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("no se pudo calcular el verificador 12c de Oracle", e);
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            sb.append(Character.toUpperCase(Character.forDigit((x >> 4) & 0xF, 16)))
                    .append(Character.toUpperCase(Character.forDigit(x & 0xF, 16)));
        }
        return sb.toString();
    }
}
