package com.jofrantoba.go.adaptador;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Transporte <b>TLS 1.3</b> al canal <b>OpenBao</b> (proveedor de credenciales) — cierra el último
 * hueco de {@code GO-19}. OpenBao se arranca en modo {@code -dev-tls}: sirve HTTPS con una CA que
 * autogenera; se extrae esa CA del log ({@code BAO_CACERT}) y se confía solo en ella.
 * <ul>
 *   <li><b>TLS 1.3 exacto</b>: el puerto de OpenBao es TLS-first (HTTPS), así que un handshake
 *       directo restringido a {@code TLSv1.3} prueba versión y cadena ({@link UtilTls#handshakeTls13});</li>
 *   <li><b>HTTP del adaptador sobre TLS verificado</b>: un {@link HttpClient} con la CA confiada
 *       —el mismo que consume {@code ProveedorCredencialOpenBao(baseUrl, token, http)}— llega a
 *       {@code /v1/sys/health} con 200;</li>
 *   <li><b>negativo (fail-closed)</b>: un {@link HttpClient} que no confía en la CA de OpenBao falla
 *       el handshake, no habla en claro.</li>
 * </ul>
 */
class FlujoDatosTlsOpenBaoTest {

    private static final String TOKEN = "root";

    @TempDir
    static Path tmp;

    private static GenericContainer<?> bao;
    private static String baseUrl;
    private static String host;
    private static int puerto;
    private static Path caPem;

    @BeforeAll
    static void arriba() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");

        bao = new GenericContainer<>(DockerImageName.parse("openbao/openbao:2.2.0"))
                .withEnv("BAO_DEV_ROOT_TOKEN_ID", TOKEN)
                .withCommand("server", "-dev", "-dev-tls", "-dev-listen-address=0.0.0.0:8200")
                .withExposedPorts(8200)
                .waitingFor(Wait.forHttp("/v1/sys/health").forPort(8200)
                        .usingTls().allowInsecure().forStatusCode(200));
        bao.start();
        host = bao.getHost();
        puerto = bao.getMappedPort(8200);
        baseUrl = "https://" + host + ":" + puerto;

        // OpenBao autogenera la CA y la anuncia en el log; la extraemos y confiamos solo en ella.
        // El health 200 puede preceder al volcado del banner, así que se espera la línea (anti-flaky).
        caPem = tmp.resolve("bao-ca.pem");
        bao.copyFileFromContainer(InfraLab.rutaCaEnLog(bao), caPem.toString());
    }

    @AfterAll
    static void abajo() {
        if (bao != null) {
            bao.stop();
        }
    }

    @Test
    void tls13_exacto_con_cadena_verificada() throws Exception {
        SSLContext ctx = UtilTls.contexto(UtilTls.truststorePem(caPem));
        assertEquals("TLSv1.3", UtilTls.handshakeTls13(host, puerto, ctx), "GO-19 exige TLS 1.3 exacto");
    }

    @Test
    void health_sobre_https_con_cadena_verificada() throws Exception {
        // Mismo HttpClient que consume ProveedorCredencialOpenBao(baseUrl, token, http): el adaptador
        // hereda este transporte TLS verificado.
        HttpClient cli = HttpClient.newBuilder()
                .sslContext(UtilTls.contexto(UtilTls.truststorePem(caPem)))
                .build();
        HttpResponse<String> r = cli.send(
                HttpRequest.newBuilder(URI.create(baseUrl + "/v1/sys/health"))
                        .header("X-Vault-Token", TOKEN).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), "OpenBao debe responder 200 sobre HTTPS verificado");
    }

    @Test
    void sin_confiar_la_ca_falla_cerrado() throws Exception {
        HttpClient cli = HttpClient.newBuilder()
                .sslContext(UtilTls.contexto(UtilTls.truststoreVacio()))
                .build();
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/v1/sys/health")).GET().build();
        // fail-closed: sin confiar en la CA de OpenBao, el handshake TLS falla (no habla en claro).
        assertThrows(IOException.class,
                () -> cli.send(req, HttpResponse.BodyHandlers.ofString()));
    }
}
