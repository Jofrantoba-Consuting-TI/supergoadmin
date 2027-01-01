package com.jofrantoba.go.adaptador.runtime;

import java.security.SecureRandom;

/**
 * Generación de nombres de usuario y contraseñas efímeras para el perfil <i>runtime-owned</i> (P0-04), compartida por los
 * proveedores de MySQL, SQL Server y Oracle. La contraseña se arma con un CSPRNG y un alfabeto alfanumérico: como solo se
 * usa para calcular el verificador (lo único que viaja al motor) y para probar la conexión, no necesita símbolos y nunca
 * se interpola en SQL.
 */
final class SecretoRuntime {

    private static final SecureRandom RNG = new SecureRandom();
    private static final char[] ALFA =
            "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789".toCharArray();
    private static final char[] ALFA_MINUS = "abcdefghijklmnopqrstuvwxyz0123456789".toCharArray();
    private static final char[] ALFA_MAYUS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789".toCharArray();

    private SecretoRuntime() {
    }

    /** Contraseña efímera de {@code largo} caracteres alfanuméricos. En {@code char[]} para poder borrarla. */
    static char[] secreto(int largo) {
        char[] s = new char[largo];
        for (int i = 0; i < largo; i++) {
            s[i] = ALFA[RNG.nextInt(ALFA.length)];
        }
        return s;
    }

    /** Nombre {@code prefijo + n} caracteres alfanuméricos en minúscula (MySQL, SQL Server). */
    static String usuarioMinuscula(String prefijo, int n) {
        return prefijo + aleatorio(ALFA_MINUS, n);
    }

    /** Nombre {@code prefijo + n} caracteres alfanuméricos en MAYÚSCULA (Oracle guarda los identificadores en mayúscula). */
    static String usuarioMayuscula(String prefijo, int n) {
        return prefijo + aleatorio(ALFA_MAYUS, n);
    }

    private static String aleatorio(char[] alfabeto, int largo) {
        StringBuilder b = new StringBuilder(largo);
        for (int i = 0; i < largo; i++) {
            b.append(alfabeto[RNG.nextInt(alfabeto.length)]);
        }
        return b.toString();
    }
}
