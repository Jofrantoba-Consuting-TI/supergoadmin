package com.jofrantoba.go.adaptador;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.DockerClient;
import com.jofrantoba.go.adaptador.openbao.ProveedorCredencialOpenBao;
import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.FuenteDatosMultiTenant;
import com.jofrantoba.go.contracts.puerto.ProveedorCredencial;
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
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * G4 · Caos/resiliencia <b>real</b> del plano de datos: se congela el contenedor de
 * <b>OpenBao</b> y el de la <b>BD</b> (PostgreSQL) a media operación y se verifica que el
 * broker <b>nunca abre conexión</b> mientras la dependencia no responde (fail-closed) y que
 * <b>recupera</b> al reanudarla. Extiende {@code CaosResilienciaTest} (Valkey) a las otras
 * dos dependencias del flujo rector. Se auto-aborta sin Docker.
 *
 * <p>Técnica: <b>pause/unpause</b> del contenedor (conserva el puerto). Timeouts cortos para
 * que «no responde» falle rápido: {@code requestTimeout} en el proveedor OpenBao (hardening
 * real) y {@code connectTimeout/socketTimeout} en la URL JDBC. El caso de BD usa una
 * credencial <b>estática</b> para aislar el fallo de la BD del acoplamiento OpenBao→BD.
 */
class CaosDatosResilienciaTest {

    private static final String TOKEN = "root";
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final ObjectMapper OM = new ObjectMapper();

    private static Network net;
    private static GenericContainer<?> pg;
    private static GenericContainer<?> bao;
    private static String baseUrlBao;
    private static DockerClient docker;

    private static FuenteDatosMultiTenant fuenteDinamica; // OpenBao real (para caos de OpenBao)
    private static FuenteDatosMultiTenant fuenteEstatica;  // credencial fija (para caos de BD)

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

        docker = DockerClientFactory.instance().client();
        baseUrlBao = "http://" + bao.getHost() + ":" + bao.getMappedPort(8200);
        configurarMotorDatabase();

        Descriptor descriptor = new Descriptor("desc-1", "empresa-a", "lectura", "POSTGRESQL",
                pg.getHost(), pg.getMappedPort(5432), "appdb", "SET_ROLE",
                "openbao:database/creds/rol-empresa-a");

        // Vía dinámica (OpenBao real), con tope de petición: un Vault congelado falla rápido.
        var httpConTope = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
        var proveedorBao = new ProveedorCredencialOpenBao(baseUrlBao, TOKEN, httpConTope, Duration.ofSeconds(2));
        fuenteDinamica = new FuenteDatosMultiTenantJdbc(
                new ProcesoDatasource((e, r) -> Optional.of(descriptor), proveedorBao),
                (url, usuario, secreto) -> DriverManager.getConnection(url, usuario, new String(secreto)),
                new PropagadorIdentidadPostgres());

        // Vía estática (credencial fija) con timeouts JDBC cortos: aísla el caos de la BD.
        ProveedorCredencial proveedorFijo = d ->
                new CredencialEfimera("postgres", "postgres".toCharArray(), "", Instant.now().plusSeconds(3600));
        fuenteEstatica = new FuenteDatosMultiTenantJdbc(
                new ProcesoDatasource((e, r) -> Optional.of(descriptor), proveedorFijo),
                (url, usuario, secreto) -> DriverManager.getConnection(
                        url + "?connectTimeout=3&socketTimeout=5", usuario, new String(secreto)),
                new PropagadorIdentidadPostgres());
    }

    @AfterAll
    static void abajo() {
        // Best-effort: reanuda ambos para que Testcontainers pueda limpiarlos.
        if (docker != null) {
            try { docker.unpauseContainerCmd(pg.getContainerId()).exec(); } catch (RuntimeException ig) { }
            try { docker.unpauseContainerCmd(bao.getContainerId()).exec(); } catch (RuntimeException ig) { }
        }
        if (bao != null) bao.stop();
        if (pg != null) pg.stop();
        if (net != null) net.close();
    }

    private static Concesion concesion() {
        Instant ahora = Instant.now();
        return new Concesion("c-1", "empresa-a", "lectura", "ana@empresa-a", ahora, ahora.plusSeconds(900));
    }

    /** True solo si se abrió una conexión; cualquier fallo cuenta como denegación (fail-closed). */
    private static boolean abre(FuenteDatosMultiTenant fuente, Concesion c) {
        try (Connection con = fuente.getConnection(c)) {
            return con != null && con.isValid(3);
        } catch (Exception falloInfra) {
            return false;
        }
    }

    private static boolean esperaRecuperacion(FuenteDatosMultiTenant fuente) throws InterruptedException {
        for (int i = 0; i < 30; i++) {
            if (abre(fuente, concesion())) return true;
            Thread.sleep(500);
        }
        return false;
    }

    @Test
    void openbao_congelado_es_fail_closed_y_recupera() throws InterruptedException {
        assertTrue(abre(fuenteDinamica, concesion()), "con OpenBao vivo debe abrir (credencial dinámica)");

        docker.pauseContainerCmd(bao.getContainerId()).exec();
        try {
            assertFalse(abre(fuenteDinamica, concesion()),
                    "OpenBao sin responder → no emite credencial → no abre (fail-closed)");
        } finally {
            docker.unpauseContainerCmd(bao.getContainerId()).exec();
        }

        assertTrue(esperaRecuperacion(fuenteDinamica), "tras reanudar OpenBao, el flujo vuelve a operar");
    }

    @Test
    void bd_congelada_es_fail_closed_y_recupera() throws InterruptedException {
        assertTrue(abre(fuenteEstatica, concesion()), "con la BD viva debe abrir");

        docker.pauseContainerCmd(pg.getContainerId()).exec();
        try {
            assertFalse(abre(fuenteEstatica, concesion()),
                    "BD sin responder → no abre (fail-closed, acotado por socketTimeout)");
        } finally {
            docker.unpauseContainerCmd(pg.getContainerId()).exec();
        }

        assertTrue(esperaRecuperacion(fuenteEstatica), "tras reanudar la BD, el flujo vuelve a operar");
    }

    // --- configuración del motor database de OpenBao (igual que el walking skeleton real) ---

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
