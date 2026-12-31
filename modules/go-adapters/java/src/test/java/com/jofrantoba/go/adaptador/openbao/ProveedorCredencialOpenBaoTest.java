package com.jofrantoba.go.adaptador.openbao;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Integración del adaptador OpenBao contra OpenBao + PostgreSQL reales (Testcontainers),
 * replicando la configuración de SPK-02. Si Docker no está disponible, se aborta.
 */
class ProveedorCredencialOpenBaoTest {

    private static final String TOKEN = "root";
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final ObjectMapper OM = new ObjectMapper();

    private static Network net;
    private static GenericContainer<?> pg;
    private static GenericContainer<?> bao;
    private static String baseUrl;
    private static ProveedorCredencialOpenBao proveedor;

    private static final Descriptor DESCRIPTOR = new Descriptor(
            "desc-1", "empresa-a", "lectura", "POSTGRESQL",
            "pg-lab", 5432, "appdb", "SET_ROLE", "openbao:database/creds/rol-empresa-a");

    @BeforeAll
    static void arriba() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        net = Network.newNetwork();

        pg = new GenericContainer<>(DockerImageName.parse("postgres:16-alpine"))
                .withNetwork(net).withNetworkAliases("pg-lab")
                .withEnv("POSTGRES_USER", "postgres")
                .withEnv("POSTGRES_PASSWORD", "postgres")
                .withEnv("POSTGRES_DB", "appdb")
                .withCopyFileToContainer(
                        MountableFile.forClasspathResource("init-openbao.sql"),
                        "/docker-entrypoint-initdb.d/init.sql")
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));
        pg.start();

        bao = new GenericContainer<>(DockerImageName.parse("openbao/openbao:2.2.0"))
                .withNetwork(net).withNetworkAliases("openbao")
                .withEnv("BAO_DEV_ROOT_TOKEN_ID", TOKEN)
                .withCommand("server", "-dev", "-dev-listen-address=0.0.0.0:8200")
                .withExposedPorts(8200)
                .waitingFor(Wait.forHttp("/v1/sys/health").forPort(8200).forStatusCode(200));
        bao.start();

        baseUrl = "http://" + bao.getHost() + ":" + bao.getMappedPort(8200);
        configurarMotorDatabase();
        proveedor = new ProveedorCredencialOpenBao(baseUrl, TOKEN);
    }

    @AfterAll
    static void abajo() {
        if (bao != null) bao.stop();
        if (pg != null) pg.stop();
        if (net != null) net.close();
    }

    @Test
    void emite_credencial_dinamica_con_lease() {
        CredencialEfimera c = proveedor.obtener(DESCRIPTOR);
        assertFalse(c.usuario().isBlank(), "usuario dinámico presente");
        assertTrue(c.secreto().length > 0, "secreto presente");
        assertFalse(c.leaseId().isBlank(), "lease presente");
        assertTrue(c.expiraEn().isAfter(Instant.now()), "TTL futuro");
    }

    @Test
    void cada_llamada_emite_un_usuario_distinto() {
        CredencialEfimera a = proveedor.obtener(DESCRIPTOR);
        CredencialEfimera b = proveedor.obtener(DESCRIPTOR);
        assertNotEquals(a.usuario(), b.usuario(), "credenciales efímeras frescas por llamada");
    }

    // --- configuración del motor database, equivalente a run-spk-02.sh ---

    private static void configurarMotorDatabase() throws Exception {
        post("sys/mounts/database", Map.of("type", "database"));

        post("database/config/pg-lab", Map.of(
                "plugin_name", "postgresql-database-plugin",
                "allowed_roles", "rol-empresa-a",
                "connection_url", "postgresql://{{username}}:{{password}}@pg-lab:5432/appdb?sslmode=disable",
                "username", "postgres",
                "password", "postgres"));

        post("database/roles/rol-empresa-a", Map.of(
                "db_name", "pg-lab",
                "creation_statements",
                "CREATE ROLE \"{{name}}\" WITH LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}'; "
                        + "GRANT rol_app_lectura TO \"{{name}}\";",
                "revocation_statements",
                "REVOKE rol_app_lectura FROM \"{{name}}\"; DROP ROLE IF EXISTS \"{{name}}\";",
                "default_ttl", "15m",
                "max_ttl", "1h"));
    }

    private static void post(String ruta, Map<String, String> cuerpo) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/v1/" + ruta))
                .header("X-Vault-Token", TOKEN)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(OM.writeValueAsString(cuerpo)))
                .build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) {
            throw new IllegalStateException("config " + ruta + " -> " + resp.statusCode() + " " + resp.body());
        }
    }
}
