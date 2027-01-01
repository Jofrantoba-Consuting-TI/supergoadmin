package com.jofrantoba.go.adaptador.runtime;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * El SHA-256 crypt que usa {@code caching_sha2_password} se valida contra el vector público de referencia de Drepper
 * ({@code $5$}), sin necesidad de un contenedor. Si este vector pasa, el algoritmo es correcto; la prueba E2E solo
 * confirma después el ensamblado {@code $A$005$} y que MySQL acepta la credencial.
 */
class VerificadorCachingSha2Test {

    @Test
    void vector_de_referencia_sha256_crypt() {
        // crypt("Hello world!", "$5$saltstring") == "$5$saltstring$5B8vYYiY.CVt1RlTTf8KbXBH3hsxY/GNooZaBBGWEc5"
        byte[] hash = VerificadorCachingSha2.sha256crypt(
                "Hello world!".getBytes(StandardCharsets.UTF_8),
                "saltstring".getBytes(StandardCharsets.US_ASCII),
                5000);
        assertEquals("5B8vYYiY.CVt1RlTTf8KbXBH3hsxY/GNooZaBBGWEc5", new String(hash, StandardCharsets.US_ASCII));
    }
}
