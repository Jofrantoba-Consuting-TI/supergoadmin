package com.jofrantoba.go.adaptador;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jofrantoba.go.adaptador.openbao.ProveedorCredencialOpenBao;
import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.FuenteDatosMultiTenant;
import com.jofrantoba.go.cp.adaptador.FuenteDatosMultiTenantJdbc;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
import com.jofrantoba.go.cp.proceso.ProcesoDatasource;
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
import java.sql.DriverManager;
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
 * Walking skeleton de INC-01 <b>contra infraestructura real</b> (HAB-05): cablea los
 * adaptadores reales (OpenBao + PostgreSQL) con Process y abre una conexión JDBC de
 * verdad. Prueba la hipótesis del incremento de extremo a extremo:
 * <ul>
 *   <li>la app <b>no maneja credenciales</b> (vienen de OpenBao, dinámicas);</li>
 *   <li>la conexión usa un <b>usuario efímero</b> distinto del admin;</li>
 *   <li>la <b>identidad del usuario final</b> queda propagada para RLS;</li>
 *   <li>la consulta respeta el <b>rol concedido</b> (rol_app_lectura).</li>
 * </ul>
 */
class FlujoDatosRealTest {

    private static final String TOKEN = "root";
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final ObjectMapper OM = new ObjectMapper();

    private static Network net;
    private static GenericContainer<?> pg;
    private static GenericContainer<?> bao;
    private static String baseUrlBao;
    private static FuenteDatosMultiTenant fuente;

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

        // --- Composición raíz: adaptadores REALES + Process ---
        var proveedor = new ProveedorCredencialOpenBao(baseUrlBao, TOKEN);
        Descriptor descriptor = new Descriptor("desc-1", "empresa-a", "lectura", "POSTGRESQL",
                pg.getHost(), pg.getMappedPort(5432), "appdb", "SET_ROLE",
                "openbao:database/creds/rol-empresa-a");
        var servicio = new ProcesoDatasource((e, r) -> Optional.of(descriptor), proveedor);
        fuente = new FuenteDatosMultiTenantJdbc(
                servicio,
                (url, usuario, secreto) -> DriverManager.getConnection(url, usuario, new String(secreto)),
                new PropagadorIdentidadPostgres());
    }

    @AfterAll
    static void abajo() {
        if (bao != null) bao.stop();
        if (pg != null) pg.stop();
        if (net != null) net.close();
    }

    @Test
    void conexion_sin_credenciales_con_identidad_propagada() throws Exception {
        Instant ahora = Instant.now();
        Concesion concesion = new Concesion("c-1", "empresa-a", "lectura", "ana@empresa-a",
                ahora, ahora.plusSeconds(900));
        try (Connection c = fuente.getConnection(concesion);
             Statement st = c.createStatement()) {

            // 1) identidad del usuario final propagada (RLS)
            try (ResultSet rs = st.executeQuery("select current_setting('go.usuario_final')")) {
                assertTrue(rs.next());
                assertEquals("ana@empresa-a", rs.getString(1));
            }

            // 2) la conexión usa un usuario dinámico de OpenBao, no el admin
            try (ResultSet rs = st.executeQuery("select current_user")) {
                assertTrue(rs.next());
                assertNotEquals("postgres", rs.getString(1), "debe ser un usuario efímero, no el admin");
            }

            // 3) la consulta respeta el rol concedido (rol_app_lectura -> SELECT en t_demo)
            try (ResultSet rs = st.executeQuery("select count(*) from t_demo")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
            }
        }
    }

    // --- configuración del motor database (equivalente a run-spk-02.sh) ---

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
