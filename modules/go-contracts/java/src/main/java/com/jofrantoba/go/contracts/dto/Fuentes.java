package com.jofrantoba.go.contracts.dto;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Una <b>fuente</b> es el nombre lógico de una base de datos de la empresa ("ventas", "rrhh"). Cada pool se
 * identifica por (empresa, fuente, rol); quien no indica fuente usa {@link #PRINCIPAL}.
 */
public final class Fuentes {

    public static final String PRINCIPAL = "principal";

    private static final Pattern VALIDA = Pattern.compile("[a-z0-9][a-z0-9_-]{0,62}");
    private static final String SEP = "\u001f";

    private Fuentes() {
    }

    /** Devuelve la fuente ({@code null} es la principal), o falla si el nombre no es válido. */
    public static String validar(String fuente) {
        if (fuente == null) {
            return PRINCIPAL;
        }
        if (!VALIDA.matcher(fuente).matches()) {
            throw new IllegalArgumentException(
                    "fuente no válida: use minúsculas, números, '-' o '_', hasta 63 caracteres");
        }
        return fuente;
    }

    /**
     * El rol dentro de su fuente: {@code rrhh:lectura}; en la principal, solo {@code lectura}. Es el rol que
     * debe traer el token, el de la política de operaciones y el de la rotación: tener {@code lectura} en
     * una base no da acceso a otra.
     */
    public static String rolCalificado(String fuente, String rol) {
        return PRINCIPAL.equals(validar(fuente)) ? rol : fuente + ":" + rol;
    }

    /**
     * Nombre de aplicación con el que las conexiones de este pool se presentan a la BD. Permite reconocerlas aunque su
     * usuario ya no exista. Igual en .NET.
     */
    public static String marcaSesion(String empresa, String fuente, String rol) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256")
                    .digest((empresa + SEP + rolCalificado(fuente, rol)).getBytes(StandardCharsets.UTF_8));
            return "go-" + HexFormat.of().formatHex(h, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Ámbito del cupo: cada fuente de cada empresa tiene su propio límite. En la principal es la empresa. */
    public static String ambitoCupo(String empresa, String fuente) {
        if (empresa.isEmpty() || empresa.contains(SEP)) {
            throw new IllegalArgumentException("nombre de empresa no válido");
        }
        return PRINCIPAL.equals(validar(fuente)) ? empresa : empresa + SEP + fuente;
    }

    /**
     * Ámbito del cupo de un servidor de BD, que comparten todas las empresas con bases en él. Es el servidor tal como
     * está escrito en el descriptor: un alias o la IP del mismo equipo cuentan aparte.
     */
    public static String ambitoServidor(String motor, String host, int puerto) {
        return String.join(SEP, "", motor, host.toLowerCase(Locale.ROOT), Integer.toString(puerto));
    }

    /** {@code [motor, host, puerto]} si es un {@link #ambitoServidor}; vacío si es el de una base. */
    public static Optional<String[]> deAmbitoServidor(String ambito) {
        return ambito.startsWith(SEP) ? Optional.of(ambito.substring(SEP.length()).split(SEP, -1)) : Optional.empty();
    }

    /** {@code [empresa, fuente]} de un {@link #ambitoCupo}. */
    public static String[] deAmbitoCupo(String ambito) {
        int i = ambito.indexOf(SEP);
        return i < 0 ? new String[]{ambito, PRINCIPAL}
                : new String[]{ambito.substring(0, i), ambito.substring(i + SEP.length())};
    }
}
