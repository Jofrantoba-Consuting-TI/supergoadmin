package com.jofrantoba.go.adaptador.jdbc;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jofrantoba.go.adaptador.openbao.ProveedorCredencialOpenBao;
import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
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
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * T2 · Rotación en caliente (INC-02): un pool HikariCP respaldado por credenciales
 * dinámicas de OpenBao. Rotar la raíz NO corta las conexiones vivas y las conexiones
 * físicas nuevas toman credenciales frescas (SPK-02 P5, productizado).
 */
class RotacionEnCalienteTest {

    private static final String TOKEN = "root";
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final ObjectMapper OM = new ObjectMapper();

    private static Network net;
    private static GenericContainer<?> pg;
    private static GenericContainer<?> bao;
    private static String baseUrlBao;
    private static FuenteDatosMultiTenantHikari fuente;

    private static final Concesion CONCESION = new Concesion(
            "c-1", "empresa-a", "lectura", "ana@empresa-a",
            Instant.now(), Instant.now().plusSeconds(1800));

    @BeforeAll
    static void arriba() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        net = Network.newNetwork();

        pg = new GenericContainer<>(DockerImageName.parse("postgres:16-alpine"))
                .withNetwork(net).withNetworkAliases("pg-lab")
                .withEnv("POSTGRES_USER", "postgres")
                .withEnv("POSTGRES_PASSWORD", "postgres")
                .withEnv("POSTGRES_DB", "appdb")
                .withExposedPorts(5432)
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

        baseUrlBao = "http://" + bao.getHost() + ":" + bao.getMappedPort(8200);
        configurarMotorDatabase();

        Descriptor d = new Descriptor("desc-1", "empresa-a", "lectura", "POSTGRESQL",
                pg.getHost(), pg.getMappedPort(5432), "appdb", "SET_ROLE",
                "openbao:database/creds/rol-empresa-a");
        fuente = new FuenteDatosMultiTenantHikari(
                (e, r) -> Optional.of(d),
                new ProveedorCredencialOpenBao(baseUrlBao, TOKEN),
                new PropagadorIdentidadPostgres(),
                3);
    }

    @AfterAll
    static void abajo() {
        if (fuente != null) fuente.close();
        if (bao != null) bao.stop();
        if (pg != null) pg.stop();
        if (net != null) net.close();
    }

    @Test
    void rotar_raiz_no_corta_conexiones_vivas_y_las_nuevas_usan_credencial_fresca() throws Exception {
        // Conexión viva A (usuario dinámico A), identidad propagada.
        Connection a = fuente.getConnection(CONCESION);
        String usuarioA = unaFila(a, "select current_user");
        assertEquals("ana@empresa-a", unaFila(a, "select current_setting('go.usuario_final')"));
        assertNotEquals("postgres", usuarioA);

        // Rotación de la raíz (cambia la clave admin que OpenBao gestiona; no toca a A).
        rotarRaiz();

        // A SIGUE viva tras rotar.
        assertEquals("1", unaFila(a, "select 1"));

        // Conexión física NUEVA B: toma credencial dinámica fresca (A sigue prestada).
        Connection b = fuente.getConnection(CONCESION);
        String usuarioB = unaFila(b, "select current_user");
        assertEquals("ana@empresa-a", unaFila(b, "select current_setting('go.usuario_final')"));
        assertNotEquals("postgres", usuarioB);
        assertNotEquals(usuarioA, usuarioB, "cada conexión física usa un usuario dinámico distinto");

        a.close();
        b.close();
    }

    // --- utilidades ---

    private static String unaFila(Connection c, String sql) throws Exception {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static void rotarRaiz() throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrlBao + "/v1/database/rotate-root/pg-lab"))
                .header("X-Vault-Token", TOKEN)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
        assertTrue(resp.statusCode() < 300, "rotate-root -> " + resp.statusCode() + " " + resp.body());
    }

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
                "default_ttl", "15m", "max_ttl", "1h"));
    }

    private static void post(String ruta, Map<String, String> cuerpo) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrlBao + "/v1/" + ruta))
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
