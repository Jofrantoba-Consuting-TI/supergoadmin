package com.jofrantoba.go.adaptador.valkey;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.crypto.GoSym1;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;
import redis.clients.jedis.JedisPooled;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Integración del adaptador Valkey contra un Valkey real (Testcontainers).
 * Si Docker no está disponible, la clase se aborta (no rompe el build).
 */
class RegistroConcesionValkeyTest {

    private static final byte[] K_INDEX = "indice-lab-32-bytes-xxxxxxxxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final byte[] K_SEAL = "sello-lab-32-bytes-aes256-xxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final String PREFIJO = "go:concesion:";

    private static GenericContainer<?> valkey;
    private static JedisPooled jedis;
    private static RegistroConcesionValkey registro;

    @BeforeAll
    static void arriba() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        valkey = new GenericContainer<>(DockerImageName.parse("valkey/valkey:8.1-alpine"))
                .withExposedPorts(6379);
        valkey.start();
        jedis = new JedisPooled(valkey.getHost(), valkey.getMappedPort(6379));
        registro = new RegistroConcesionValkey(jedis, K_INDEX, K_SEAL, PREFIJO);
    }

    @AfterAll
    static void abajo() {
        if (jedis != null) {
            jedis.close();
        }
        if (valkey != null) {
            valkey.stop();
        }
    }

    private static Concesion concesion(String usuario, Duration ttl) {
        Instant ahora = Instant.now();
        return new Concesion(UUID.randomUUID().toString(), "empresa-a", "lectura", usuario,
                ahora, ahora.plus(ttl));
    }

    @Test
    void guarda_y_resuelve() {
        String token = "tok-" + UUID.randomUUID();
        registro.guardar(concesion("ana@empresa-a", Duration.ofMinutes(10)), token, Duration.ofMinutes(10));

        Optional<Concesion> c = registro.resolver(token);
        assertTrue(c.isPresent());
        assertEquals("ana@empresa-a", c.get().usuarioFinal());
    }

    @Test
    void la_clave_es_hmac_no_el_token_y_nada_en_claro() {
        String token = "tok-" + UUID.randomUUID();
        registro.guardar(concesion("bruno@empresa-a", Duration.ofMinutes(10)), token, Duration.ofMinutes(10));

        Set<String> claves = jedis.keys(PREFIJO + "*");
        assertFalse(claves.contains(PREFIJO + token), "la clave no debe ser el token");
        assertTrue(claves.stream().anyMatch(k -> k.length() == PREFIJO.length() + 64), "clave = HMAC hex(64)");

        // el valor almacenado está cifrado: no contiene el usuario en claro
        byte[] raw = jedis.get((PREFIJO + GoSym1Hex(token)).getBytes(StandardCharsets.UTF_8));
        assertFalse(new String(raw, StandardCharsets.ISO_8859_1).contains("bruno@empresa-a"));
    }

    @Test
    void expira_por_ttl() throws InterruptedException {
        String token = "tok-" + UUID.randomUUID();
        registro.guardar(concesion("ana", Duration.ofSeconds(1)), token, Duration.ofSeconds(1));
        assertTrue(registro.resolver(token).isPresent());
        Thread.sleep(1500);
        assertTrue(registro.resolver(token).isEmpty(), "Valkey purga por TTL (fail-closed)");
    }

    @Test
    void revocar_elimina() {
        String token = "tok-" + UUID.randomUUID();
        registro.guardar(concesion("ana", Duration.ofMinutes(10)), token, Duration.ofMinutes(10));
        registro.revocar(token);
        assertTrue(registro.resolver(token).isEmpty());
    }

    /** GO-13: la concesión que guardó .NET se resuelve en Java, con la misma clave y los mismos datos. */
    @Test
    void resuelve_la_concesion_que_guardo_dotnet() throws Exception {
        File archivo = new File("../vectors/concesion-valkey-1-vectors.json");
        ObjectMapper om = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
        ObjectNode v = (ObjectNode) om.readTree(archivo);
        var n = v.get("concesion");
        String token = v.get("token").asText();
        Concesion esperada = new Concesion(n.get("id").asText(), n.get("empresa").asText(), n.get("rol").asText(),
                n.get("usuario").asText(), Instant.ofEpochMilli(n.get("emitida_ms").asLong()),
                Instant.ofEpochMilli(n.get("expira_ms").asLong()));
        byte[] clave = (PREFIJO + GoSym1Hex(token)).getBytes(StandardCharsets.UTF_8);

        if ("GENERAR".equals(v.get("valor_java_hex").asText())) {
            registro.guardar(esperada, token, Duration.ofMinutes(1));
            v.put("valor_java_hex", GoSym1.toHex(jedis.get(clave)));
            v.put("clave_esperada", new String(clave, StandardCharsets.UTF_8));
            om.writeValue(archivo, v);
        }
        assertEquals(v.get("clave_esperada").asText(), new String(clave, StandardCharsets.UTF_8));
        for (String de : new String[] {"valor_java_hex", "valor_dotnet_hex"}) {
            if (!"GENERAR".equals(v.get(de).asText())) {
                jedis.set(clave, GoSym1.fromHex(v.get(de).asText()));
                assertEquals(Optional.of(esperada), registro.resolver(token), de);
            }
        }
    }

    // Reproduce la clave HMAC para leer el valor crudo en la prueba.
    private static String GoSym1Hex(String token) {
        return com.jofrantoba.go.crypto.GoSym1.toHex(
                com.jofrantoba.go.crypto.GoSym1.blindIndex(K_INDEX, token.getBytes(StandardCharsets.UTF_8)));
    }
}
