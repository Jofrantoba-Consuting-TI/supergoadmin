package com.jofrantoba.go.adaptador;

import com.jofrantoba.go.adaptador.valkey.RegistroConcesionValkey;
import com.jofrantoba.go.contracts.dto.Concesion;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.exceptions.JedisException;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Transporte <b>TLS 1.3</b> al canal <b>Valkey</b> (registro de concesiones) — cierra el último hueco
 * de {@code GO-19} en la BD/infraestructura. El servidor se restringe a 1.3 con cert propio y
 * {@code tls-auth-clients no} (TLS de servidor); el cliente verifica contra el truststore.
 * <ul>
 *   <li><b>TLS 1.3 exacto</b>: el puerto TLS de Valkey es TLS-first, así que un handshake directo
 *       restringido a {@code TLSv1.3} prueba versión y cadena ({@link UtilTls#handshakeTls13});</li>
 *   <li><b>adaptador real sobre TLS</b>: {@link RegistroConcesionValkey} guarda y resuelve una
 *       concesión por un {@code JedisPooled} con SSL → round-trip correcto sobre el canal cifrado;</li>
 *   <li><b>negativo (fail-closed)</b>: con truststore incorrecto la operación falla, no opera en claro.</li>
 * </ul>
 */
class FlujoDatosTlsValkeyTest {

    private static final byte[] K_INDEX = "indice-lab-32-bytes-xxxxxxxxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final byte[] K_SEAL = "sello-lab-32-bytes-aes256-xxxxxx".getBytes(StandardCharsets.UTF_8);

    @TempDir
    static Path certDir;

    private static CertificadosTlsLab.Material tls;
    private static GenericContainer<?> valkey;
    private static String host;
    private static int puerto;

    @BeforeAll
    static void arriba() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        tls = CertificadosTlsLab.generar(certDir);

        valkey = new GenericContainer<>(DockerImageName.parse("valkey/valkey:8.1-alpine"))
                .withExposedPorts(6379)
                .withCopyFileToContainer(
                        MountableFile.forHostPath(tls.serverCrt(), 0644), "/certs/server.crt")
                .withCopyFileToContainer(
                        MountableFile.forHostPath(tls.serverKey(), 0644), "/certs/server.key")
                .withCommand("valkey-server",
                        "--tls-port", "6379", "--port", "0",
                        "--tls-cert-file", "/certs/server.crt",
                        "--tls-key-file", "/certs/server.key",
                        "--tls-ca-cert-file", "/certs/server.crt",
                        "--tls-auth-clients", "no",       // TLS de servidor (no exigimos cert de cliente)
                        "--tls-protocols", "TLSv1.3")      // GO-19: el servidor solo ofrece 1.3
                .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1));
        valkey.start();
        host = valkey.getHost();
        puerto = valkey.getMappedPort(6379);
    }

    @AfterAll
    static void abajo() {
        if (valkey != null) {
            valkey.stop();
        }
    }

    @Test
    void tls13_exacto_con_cadena_verificada() throws Exception {
        SSLContext ctx = UtilTls.contexto(
                UtilTls.truststorePkcs12(tls.truststore(), CertificadosTlsLab.password().toCharArray()));
        assertEquals("TLSv1.3", UtilTls.handshakeTls13(host, puerto, ctx), "GO-19 exige TLS 1.3 exacto");
    }

    @Test
    void registro_concesion_round_trip_sobre_tls() throws Exception {
        try (JedisPooled jedis = jedisTls(tls.truststore())) {
            var registro = new RegistroConcesionValkey(jedis, K_INDEX, K_SEAL, "go:concesion:");
            Instant ahora = Instant.now();
            Concesion c = new Concesion("c-tls", "empresa-a", "lectura", "ana@empresa-a",
                    ahora, ahora.plusSeconds(1800));

            registro.guardar(c, "tok-tls-1", Duration.ofSeconds(60));
            Optional<Concesion> leido = registro.resolver("tok-tls-1");

            assertTrue(leido.isPresent(), "la concesión debe resolverse sobre el canal TLS");
            assertEquals("ana@empresa-a", leido.get().usuarioFinal());
        }
    }

    @Test
    void truststore_incorrecto_falla_cerrado() throws Exception {
        try (JedisPooled jedis = jedisTls(tls.truststoreIncorrecta())) {
            var registro = new RegistroConcesionValkey(jedis, K_INDEX, K_SEAL, "go:concesion:");
            // La validación TLS falla en la primera operación: no se opera en claro.
            assertThrows(JedisException.class, () -> registro.resolver("tok-x"));
        }
    }

    private static JedisPooled jedisTls(Path truststore) throws Exception {
        SSLContext ctx = UtilTls.contexto(
                UtilTls.truststorePkcs12(truststore, CertificadosTlsLab.password().toCharArray()));
        SSLParameters sp = new SSLParameters();
        sp.setEndpointIdentificationAlgorithm("HTTPS"); // verifica SAN == host
        sp.setProtocols(new String[] {"TLSv1.3"});
        var cfg = DefaultJedisClientConfig.builder()
                .ssl(true)
                .sslSocketFactory(ctx.getSocketFactory())
                .sslParameters(sp)
                .connectionTimeoutMillis(4000)
                .socketTimeoutMillis(4000)
                .build();
        return new JedisPooled(new HostAndPort(host, puerto), cfg);
    }
}
