package com.jofrantoba.go.adaptador.runtime;

import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Calcula el <b>verificador SCRAM-SHA-256</b> de PostgreSQL a partir de una contraseña generada por el runtime. Lo que
 * viaja al motor (y queda en {@code pg_authid} y en cualquier log de sentencias) es el verificador, nunca la contraseña
 * en claro: base de la propiedad <i>runtime-owned</i> del secreto (P0-04).
 *
 * <p>Formato, según el protocolo SCRAM (RFC 5802) tal como lo almacena PostgreSQL:
 * {@code SCRAM-SHA-256$<iteraciones>:<base64(sal)>$<base64(StoredKey)>:<base64(ServerKey)>}.
 */
final class VerificadorScramSha256 {

    private static final int ITERACIONES = 4096;
    private static final SecureRandom RNG = new SecureRandom();

    private VerificadorScramSha256() {
    }

    /** La contraseña se genera con un alfabeto ASCII, así que SASLprep es un no-op y PBKDF2 (UTF-8) coincide con el motor. */
    static String de(char[] password) {
        try {
            byte[] sal = new byte[16];
            RNG.nextBytes(sal);
            byte[] salted = pbkdf2(password, sal);
            byte[] clientKey = hmac(salted, "Client Key");
            byte[] storedKey = MessageDigest.getInstance("SHA-256").digest(clientKey);
            byte[] serverKey = hmac(salted, "Server Key");
            Base64.Encoder b64 = Base64.getEncoder();
            return "SCRAM-SHA-256$" + ITERACIONES + ":" + b64.encodeToString(sal)
                    + "$" + b64.encodeToString(storedKey) + ":" + b64.encodeToString(serverKey);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("no se pudo calcular el verificador SCRAM-SHA-256", e);
        }
    }

    private static byte[] pbkdf2(char[] password, byte[] sal) throws GeneralSecurityException {
        PBEKeySpec spec = new PBEKeySpec(password, sal, ITERACIONES, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } finally {
            spec.clearPassword(); // borra la copia del spec; el char[] del llamador queda intacto
        }
    }

    private static byte[] hmac(byte[] clave, String mensaje) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(clave, "HmacSHA256"));
        return mac.doFinal(mensaje.getBytes(StandardCharsets.UTF_8));
    }
}
