package com.jofrantoba.go.crypto;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Prueba de paridad / referencia GO-SYM-1 (Java es la referencia).
 * <p>Para cada vector: valida round-trip (open(seal(x)) == x) y, si el campo
 * esperado esta en "GENERAR", lo CALCULA y reescribe el archivo. En corridas
 * posteriores asserta contra el valor ya fijado. Luego .NET debe reproducirlo.
 */
class VectorParityTest {

    private static final String DEFAULT_PATH = "../vectors/go-sym-1-vectors.json";

    @Test
    void aeadYBlindIndexSonDeterministicosYReproducibles() throws Exception {
        File file = new File(System.getProperty("go.vectors", DEFAULT_PATH));
        ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
        JsonNode root = mapper.readTree(file);
        boolean changed = false;

        for (JsonNode v : root.get("aead")) {
            byte[] key = GoSym1.fromHex(v.get("key_hex").asText());
            byte[] nonce = GoSym1.fromHex(v.get("nonce_hex").asText());
            byte[] aad = GoSym1.fromHex(v.get("aad_hex").asText());
            byte[] pt = GoSym1.fromHex(v.get("plaintext_hex").asText());

            byte[] sealed = GoSym1.seal(key, nonce, aad, pt);
            assertArrayEquals(pt, GoSym1.open(key, nonce, aad, sealed),
                    "round-trip fallo en " + v.get("id").asText());

            String got = GoSym1.toHex(sealed);
            String exp = v.get("esperado_ciphertag_hex").asText();
            if ("GENERAR".equals(exp)) {
                ((ObjectNode) v).put("esperado_ciphertag_hex", got);
                changed = true;
            } else {
                assertEquals(exp, got, "AEAD divergente en " + v.get("id").asText());
            }
        }

        for (JsonNode v : root.get("aead_envelope")) {
            String kid = v.get("kid").asText();
            byte[] key = GoSym1.fromHex(v.get("key_hex").asText());
            byte[] nonce = GoSym1.fromHex(v.get("nonce_hex").asText());
            byte[] aad = v.get("aad_utf8").asText().getBytes(StandardCharsets.UTF_8);
            byte[] pt = GoSym1.fromHex(v.get("plaintext_hex").asText());

            String sobre = GoSym1.sellarSobreConNonce(kid, key, nonce, aad, pt);
            assertEquals(kid, GoSym1.kidDe(sobre), "kid del sobre en " + v.get("id").asText());
            assertArrayEquals(pt, GoSym1.abrirSobre(sobre, key, aad),
                    "round-trip de sobre fallo en " + v.get("id").asText());

            String exp = v.get("esperado_sobre").asText();
            if ("GENERAR".equals(exp)) {
                ((ObjectNode) v).put("esperado_sobre", sobre);
                changed = true;
            } else {
                assertEquals(exp, sobre, "sobre divergente en " + v.get("id").asText());
            }
        }

        for (JsonNode v : root.get("blind_index")) {
            byte[] key = GoSym1.fromHex(v.get("key_hex").asText());
            byte[] input = v.get("input_utf8").asText().getBytes(StandardCharsets.UTF_8);
            String got = GoSym1.toHex(GoSym1.blindIndex(key, input));
            String exp = v.get("esperado_hex").asText();
            if ("GENERAR".equals(exp)) {
                ((ObjectNode) v).put("esperado_hex", got);
                changed = true;
            } else {
                assertEquals(exp, got, "blind index divergente en " + v.get("id").asText());
            }
        }

        if (changed) {
            mapper.writerWithDefaultPrettyPrinter().writeValue(file, root);
            System.out.println("[go-crypto] vectores de referencia generados por Java: " + file);
        }
    }

    /**
     * Conformidad de COMPORTAMIENTO (GO-13): un implementador conforme no solo reproduce
     * los bytes, también <b>rechaza</b> lo que debe. Estos casos no llevan "esperado": la
     * aserción es «debe fallar» / «debe diferir». .NET asserta exactamente lo mismo.
     */
    @Test
    void conformidadNegativa_rechazosSimetricos() throws Exception {
        File file = new File(System.getProperty("go.vectors", DEFAULT_PATH));
        JsonNode n = new ObjectMapper().readTree(file).get("negativos");

        String kid = n.get("kid").asText();
        byte[] key = GoSym1.fromHex(n.get("key_hex").asText());
        byte[] keyMala = GoSym1.fromHex(n.get("key_malo_hex").asText());
        byte[] nonce = GoSym1.fromHex(n.get("nonce_hex").asText());
        byte[] aad = n.get("aad_utf8").asText().getBytes(StandardCharsets.UTF_8);
        byte[] aadMala = n.get("aad_alterada_utf8").asText().getBytes(StandardCharsets.UTF_8);
        byte[] pt = GoSym1.fromHex(n.get("plaintext_hex").asText());

        String sobre = GoSym1.sellarSobreConNonce(kid, key, nonce, aad, pt);

        // 1) AAD alterada → autenticación falla (el contexto es parte del sello).
        assertThrows(RuntimeException.class, () -> GoSym1.abrirSobre(sobre, key, aadMala),
                "AAD alterada debe fallar");
        // 2) Llave equivocada → falla.
        assertThrows(RuntimeException.class, () -> GoSym1.abrirSobre(sobre, keyMala, aad),
                "llave equivocada debe fallar");
        // 3) Ciphertext/tag alterado → falla.
        String alterado = alterarUltimoCaracterB64(sobre);
        assertThrows(RuntimeException.class, () -> GoSym1.abrirSobre(alterado, key, aad),
                "ciphertext alterado debe fallar");
        // 4) Sobre malformado → rechazo estructural.
        assertThrows(RuntimeException.class, () -> GoSym1.abrirSobre(n.get("sobre_malformado").asText(), key, aad),
                "sobre malformado debe fallar");
        // 5) Índice ciego: entradas casi iguales → índices distintos (avalancha).
        byte[] a = GoSym1.blindIndex(key, n.get("bi_input_a_utf8").asText().getBytes(StandardCharsets.UTF_8));
        byte[] b = GoSym1.blindIndex(key, n.get("bi_input_b_utf8").asText().getBytes(StandardCharsets.UTF_8));
        assertFalse(GoSym1.toHex(a).equals(GoSym1.toHex(b)), "índices ciegos de entradas distintas deben diferir");

        // Control: con AAD y llave correctas, abre.
        assertArrayEquals(pt, GoSym1.abrirSobre(sobre, key, aad), "control positivo: abre con contexto correcto");
    }

    /** Altera el último carácter del campo ciphertext (cuarto) del sobre, preservando la estructura. */
    private static String alterarUltimoCaracterB64(String sobre) {
        String[] p = sobre.split("\\.", -1);
        char[] ct = p[3].toCharArray();
        ct[ct.length - 1] = (ct[ct.length - 1] == 'A') ? 'B' : 'A';
        p[3] = new String(ct);
        return String.join(".", p);
    }
}
