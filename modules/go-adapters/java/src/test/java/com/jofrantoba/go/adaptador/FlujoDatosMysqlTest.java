package com.jofrantoba.go.adaptador;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jofrantoba.go.adaptador.openbao.ProveedorCredencialOpenBao;
import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.FuenteDatosMultiTenant;
import com.jofrantoba.go.cp.adaptador.FuenteDatosMultiTenantJdbc;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadMysql;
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
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * INC-03 · Walking skeleton en <b>MySQL</b> (M2/M3) por los <b>mismos puertos</b> y el
 * mismo Process que PostgreSQL ({@code FlujoDatosRealTest}). Única diferencia: el
 * adaptador {@link PropagadorIdentidadMysql} y la config del motor — el núcleo no cambia
 * (diseño agnóstico, AC-10/AC-11).
 */
class FlujoDatosMysqlTest {

    private static final String TOKEN = "root";
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final ObjectMapper OM = new ObjectMapper();

    private static Network net;
    private static GenericContainer<?> mysql;
    private static GenericContainer<?> bao;
    private static String baseUrlBao;
    private static FuenteDatosMultiTenant fuente;

    private static final Concesion CONCESION = new Concesion(
            "c-1", "empresa-a", "lectura", "ana@empresa-a",
            Instant.now(), Instant.now().plusSeconds(1800));

    @BeforeAll
    static void arriba() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        net = Network.newNetwork();

        mysql = new GenericContainer<>(DockerImageName.parse("mysql:8.0"))
                .withNetwork(net).withNetworkAliases("mysql-lab")
                .withEnv("MYSQL_ROOT_PASSWORD", "root")
                .withEnv("MYSQL_DATABASE", "appdb")
                .withCommand("--default-authentication-plugin=mysql_native_password")
                .withExposedPorts(3306)
                .withCopyFileToContainer(
                        MountableFile.forClasspathResource("init-mysql.sql"),
                        "/docker-entrypoint-initdb.d/init.sql")
                .waitingFor(Wait.forLogMessage(".*ready for connections.*port: 3306.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(3)));
        mysql.start();

        bao = new GenericContainer<>(DockerImageName.parse("openbao/openbao:2.2.0"))
                .withNetwork(net).withNetworkAliases("openbao")
                .withEnv("BAO_DEV_ROOT_TOKEN_ID", TOKEN)
                .withCommand("server", "-dev", "-dev-listen-address=0.0.0.0:8200")
                .withExposedPorts(8200)
                .waitingFor(Wait.forHttp("/v1/sys/health").forPort(8200).forStatusCode(200));
        bao.start();

        baseUrlBao = "http://" + bao.getHost() + ":" + bao.getMappedPort(8200);
        configurarMotorDatabaseMysql();

        Descriptor d = new Descriptor("desc-my", "empresa-a", "lectura", "MYSQL",
                mysql.getHost(), mysql.getMappedPort(3306), "appdb", "SET_SESSION_VAR",
                "openbao:database/creds/rol-empresa-a");

        // Mismo Process y mismos puertos que en PostgreSQL; solo cambia el PropagadorIdentidad.
        var servicio = new ProcesoDatasource((e, r) -> Optional.of(d),
                new ProveedorCredencialOpenBao(baseUrlBao, TOKEN));
        fuente = new FuenteDatosMultiTenantJdbc(
                servicio,
                (url, usuario, secreto) -> DriverManager.getConnection(
                        url + "?useSSL=false&allowPublicKeyRetrieval=true", usuario, new String(secreto)),
                new PropagadorIdentidadMysql());
    }

    @AfterAll
    static void abajo() {
        if (bao != null) bao.stop();
        if (mysql != null) mysql.stop();
        if (net != null) net.close();
    }

    @Test
    void flujo_rector_en_mysql_por_los_mismos_puertos() throws Exception {
        try (Connection c = fuente.getConnection(CONCESION);
             Statement st = c.createStatement()) {

            // identidad del usuario final propagada (variable de sesión)
            try (ResultSet rs = st.executeQuery("SELECT @go_usuario_final")) {
                rs.next();
                assertEquals("ana@empresa-a", rs.getString(1));
            }
            // usuario dinámico de OpenBao, no el admin
            try (ResultSet rs = st.executeQuery("SELECT CURRENT_USER()")) {
                rs.next();
                String actual = rs.getString(1);
                assertFalse(actual.startsWith("baoadmin"), "debe ser un usuario efímero, no el admin");
                assertFalse(actual.startsWith("root"), "no es root");
            }
            // consulta respeta el GRANT concedido
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t_demo")) {
                rs.next();
                assertEquals(1, rs.getInt(1));
            }
        }
    }

    private static void configurarMotorDatabaseMysql() throws Exception {
        post("sys/mounts/database", Map.of("type", "database"));
        post("database/config/mysql-lab", Map.of(
                "plugin_name", "mysql-database-plugin",
                "allowed_roles", "rol-empresa-a",
                "connection_url", "{{username}}:{{password}}@tcp(mysql-lab:3306)/",
                "username", "baoadmin",
                "password", "baoadmin"));
        post("database/roles/rol-empresa-a", Map.of(
                "db_name", "mysql-lab",
                "creation_statements",
                "CREATE USER '{{name}}'@'%' IDENTIFIED BY '{{password}}'; "
                        + "GRANT SELECT ON appdb.* TO '{{name}}'@'%';",
                "revocation_statements",
                "DROP USER '{{name}}'@'%';",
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
