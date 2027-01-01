package com.jofrantoba.go.adaptador.runtime;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;

/**
 * Calcula el verificador de contraseña de un <b>login de SQL Server</b> (2012+) a partir de una contraseña generada por el
 * runtime, para usarlo con {@code CREATE LOGIN ... WITH PASSWORD = 0x... HASHED}. Lo que viaja al motor (y queda en
 * {@code sys.sql_logins.password_hash}) es el verificador, nunca la contraseña en claro (P0-04).
 *
 * <p>Formato, 70 bytes: cabecera {@code 0x0200}, sal de 4 bytes y {@code SHA-512(UTF-16LE(contraseña) || sal)}.
 */
final class VerificadorLoginSqlServer {

    private static final SecureRandom RNG = new SecureRandom();

    private VerificadorLoginSqlServer() {
    }

    /** Devuelve el literal hexadecimal (sin {@code 0x}) del verificador, listo para {@code = 0x<...> HASHED}. */
    static String hex(char[] password) {
        try {
            byte[] sal = new byte[4];
            RNG.nextBytes(sal);
            byte[] clave = new String(password).getBytes(StandardCharsets.UTF_16LE);
            MessageDigest sha = MessageDigest.getInstance("SHA-512");
            sha.update(clave);
            sha.update(sal);
            byte[] h = sha.digest(); // 64 bytes
            byte[] todo = new byte[2 + 4 + 64];
            todo[0] = 0x02;
            todo[1] = 0x00;
            System.arraycopy(sal, 0, todo, 2, 4);
            System.arraycopy(h, 0, todo, 6, 64);
            StringBuilder sb = new StringBuilder(todo.length * 2);
            for (byte b : todo) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("no hay SHA-512 para el verificador de SQL Server", e);
        }
    }
}
