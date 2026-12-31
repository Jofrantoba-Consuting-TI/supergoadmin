package com.jofrantoba.go.adaptador;

import com.fasterxml.jackson.databind.ObjectMapper;

import javax.net.ssl.SSLContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.jofrantoba.go.adaptador.transporte.MaterialTlsBd;

/**
 * Arnés de laboratorio para probar el <b>transporte heterogéneo</b> (TLS y PLANO, en cualquier
 * combinación) de los tres canales del flujo rector —BD, OpenBao, Valkey— sin reiniciar
 * contenedores por combinación. La idea: cada dependencia se levanta <b>una sola vez sirviendo
 * los dos modos</b>, y cada caso elige el endpoint que le toca.
 *
 * <ul>
 *   <li><b>PostgreSQL</b>: {@code ssl=on} (TLS 1.3) con cert de laboratorio. Acepta conexiones
 *       cifradas <i>y</i> en claro (pg_hba por defecto), así que un mismo servidor sirve ambos modos.</li>
 *   <li><b>Valkey</b>: escucha a la vez en puerto <b>plano</b> y <b>tls-port</b> (TLS 1.3).</li>
 *   <li><b>OpenBao</b>: dos instancias, {@code -dev} (HTTP) y {@code -dev-tls} (HTTPS), ambas con el
 *       motor {@code database} apuntando al mismo PostgreSQL, de modo que el usuario dinámico existe
 *       para cualquiera de los dos.</li>
 * </ul>
 *
 * El material TLS lo genera {@link CertificadosTlsLab} (nada se commitea). Es de laboratorio.
 */
final class InfraLab implements AutoCloseable {

    private static final ObjectMapper OM = new ObjectMapper();
    static final String TOKEN = "root";
    static final String EMPRESA = "empresa-a";
    static final String ROL = "lectura";

    /** Arranque de PostgreSQL con TLS 1.3 por cert de laboratorio, cargando además el init SQL. */
    private static String arranquePgTls() {
        return String.join("; ",
                "cp /certs-src/server.crt /var/lib/postgresql/server.crt",
                "cp /certs-src/server.key /var/lib/postgresql/server.key",
                "chown postgres:postgres /var/lib/postgresql/server.crt /var/lib/postgresql/server.key",
                "chmod 600 /var/lib/postgresql/server.key",
                "chmod 644 /var/lib/postgresql/server.crt",
                "exec docker-entrypoint.sh postgres"
                        + " -c ssl=on"
                        + " -c ssl_min_protocol_version=TLSv1.3"
                        + " -c ssl_cert_file=/var/lib/postgresql/server.crt"
                        + " -c ssl_key_file=/var/lib/postgresql/server.key");
    }

    private final Network net;
    private final GenericContainer<?> pg;
    private final GenericContainer<?> valkey;
    private final GenericContainer<?> baoPlano;
    private final GenericContainer<?> baoTls;
    private final CertificadosTlsLab.Material labTls;
    private final Path baoTlsCaPem;

    InfraLab(Path certDir) throws Exception {
        this.labTls = CertificadosTlsLab.generar(certDir);
        this.net = Network.newNetwork();

        pg = new GenericContainer<>(DockerImageName.parse("postgres:16-alpine"))
                .withNetwork(net).withNetworkAliases("pg-lab")
                .withEnv("POSTGRES_USER", "postgres")
                .withEnv("POSTGRES_PASSWORD", "postgres")
                .withEnv("POSTGRES_DB", "appdb")
                .withExposedPorts(5432)
                .withCopyFileToContainer(
                        MountableFile.forClasspathResource("init-openbao.sql"),
                        "/docker-entrypoint-initdb.d/init.sql")
                .withCopyFileToContainer(MountableFile.forHostPath(labTls.serverCrt(), 0644), "/certs-src/server.crt")
                .withCopyFileToContainer(MountableFile.forHostPath(labTls.serverKey(), 0600), "/certs-src/server.key")
                .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("sh", "-ec", arranquePgTls()))
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));
        pg.start();

        valkey = new GenericContainer<>(DockerImageName.parse("valkey/valkey:8.1-alpine"))
                .withExposedPorts(6379, 6380)
                .withCopyFileToContainer(MountableFile.forHostPath(labTls.serverCrt(), 0644), "/certs/server.crt")
                .withCopyFileToContainer(MountableFile.forHostPath(labTls.serverKey(), 0644), "/certs/server.key")
                .withCommand("valkey-server",
                        "--port", "6379",               // canal PLANO
                        "--tls-port", "6380",            // canal TLS 1.3
                        "--tls-cert-file", "/certs/server.crt",
                        "--tls-key-file", "/certs/server.key",
                        "--tls-ca-cert-file", "/certs/server.crt",
                        "--tls-auth-clients", "no",
                        "--tls-protocols", "TLSv1.3")
                .waitingFor(Wait.forLogMessage(".*Ready to accept connections.*", 1));
        valkey.start();

        baoPlano = new GenericContainer<>(DockerImageName.parse("openbao/openbao:2.2.0"))
                .withNetwork(net).withNetworkAliases("openbao-plano")
                .withEnv("BAO_DEV_ROOT_TOKEN_ID", TOKEN)
                .withCommand("server", "-dev", "-dev-listen-address=0.0.0.0:8200")
                .withExposedPorts(8200)
                .waitingFor(Wait.forHttp("/v1/sys/health").forPort(8200).forStatusCode(200));
        baoPlano.start();

        baoTls = new GenericContainer<>(DockerImageName.parse("openbao/openbao:2.2.0"))
                .withNetwork(net).withNetworkAliases("openbao-tls")
                .withEnv("BAO_DEV_ROOT_TOKEN_ID", TOKEN)
                .withCommand("server", "-dev", "-dev-tls", "-dev-listen-address=0.0.0.0:8200")
                .withExposedPorts(8200)
                .waitingFor(Wait.forHttp("/v1/sys/health").forPort(8200).usingTls().allowInsecure().forStatusCode(200));
        baoTls.start();

        this.baoTlsCaPem = certDir.resolve("bao-ca.pem");
        baoTls.copyFileFromContainer(rutaCaEnLog(baoTls), baoTlsCaPem.toString());

        // Ambas instancias emiten credenciales dinámicas contra el MISMO PostgreSQL (pg-lab).
        configurarMotorDatabase(HttpClient.newHttpClient(), baseUrlBaoPlano());
        configurarMotorDatabase(clienteTlsOpenBao(), baseUrlBaoTls());
    }

    private void configurarMotorDatabase(HttpClient cli, String baseUrl) throws Exception {
        post(cli, baseUrl, "sys/mounts/database", Map.of("type", "database"));
        post(cli, baseUrl, "database/config/pg-lab", Map.of(
                "plugin_name", "postgresql-database-plugin",
                "allowed_roles", "rol-empresa-a",
                "connection_url", "postgresql://{{username}}:{{password}}@pg-lab:5432/appdb?sslmode=disable",
                "username", "postgres",
                "password", "postgres"));
        post(cli, baseUrl, "database/roles/rol-empresa-a", Map.of(
                "db_name", "pg-lab",
                "creation_statements",
                "CREATE ROLE \"{{name}}\" WITH LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}'; "
                        + "GRANT rol_app_lectura TO \"{{name}}\";",
                "revocation_statements",
                "REVOKE rol_app_lectura FROM \"{{name}}\"; DROP ROLE IF EXISTS \"{{name}}\";",
                "default_ttl", "15m", "max_ttl", "1h"));
    }

    private static void post(HttpClient cli, String baseUrl, String ruta, Map<String, String> cuerpo)
            throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/v1/" + ruta))
                .header("X-Vault-Token", TOKEN)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(OM.writeValueAsString(cuerpo)))
                .build();
        HttpResponse<String> resp = cli.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) {
            throw new IllegalStateException("config " + ruta + " -> " + resp.statusCode() + " " + resp.body());
        }
    }

    private HttpClient clienteTlsOpenBao() throws Exception {
        return HttpClient.newBuilder().sslContext(sslContextOpenBao()).build();
    }

    /**
     * Ruta de la CA que OpenBao {@code -dev-tls} autogenera y anuncia como {@code BAO_CACERT='...'}.
     * El health 200 puede llegar antes de que ese banner se vuelque al log capturado, así que se
     * espera activamente la línea (hasta ~10 s) en vez de leer el log una sola vez (evita flaky).
     */
    static String rutaCaEnLog(GenericContainer<?> bao) throws InterruptedException {
        Pattern p = Pattern.compile("BAO_CACERT='([^']+)'");
        long limite = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        do {
            Matcher m = p.matcher(bao.getLogs());
            if (m.find()) {
                return m.group(1);
            }
            Thread.sleep(200);
        } while (System.nanoTime() < limite);
        throw new IllegalStateException("OpenBao TLS no anunció BAO_CACERT en el log tras 10 s");
    }

    // --- endpoints por canal/modo ---

    String pgHost() {
        return pg.getHost();
    }

    int pgPuerto() {
        return pg.getMappedPort(5432);
    }

    String valkeyHost() {
        return valkey.getHost();
    }

    int valkeyPuertoPlano() {
        return valkey.getMappedPort(6379);
    }

    int valkeyPuertoTls() {
        return valkey.getMappedPort(6380);
    }

    String baoHostPlano() {
        return baoPlano.getHost();
    }

    int baoPuertoPlano() {
        return baoPlano.getMappedPort(8200);
    }

    String baoHostTls() {
        return baoTls.getHost();
    }

    int baoPuertoTls() {
        return baoTls.getMappedPort(8200);
    }

    private String baseUrlBaoPlano() {
        return "http://" + baoHostPlano() + ":" + baoPuertoPlano();
    }

    private String baseUrlBaoTls() {
        return "https://" + baoHostTls() + ":" + baoPuertoTls();
    }

    // --- material TLS por canal ---

    /** Material BD (PostgreSQL verify-full): la CA es el propio cert de laboratorio. */
    MaterialTlsBd materialBdPostgres() {
        return MaterialTlsBd.postgres(labTls.serverCrt());
    }

    /** SSLContext que confía en el cert de laboratorio (BD/Valkey comparten CA de lab). */
    SSLContext sslContextValkey() throws Exception {
        return UtilTls.contexto(
                UtilTls.truststorePkcs12(labTls.truststore(), CertificadosTlsLab.password().toCharArray()));
    }

    /** SSLContext que confía en la CA autogenerada por OpenBao (distinta de la de lab). */
    SSLContext sslContextOpenBao() throws Exception {
        return UtilTls.contexto(UtilTls.truststorePem(baoTlsCaPem));
    }

    @Override
    public void close() {
        if (baoTls != null) baoTls.stop();
        if (baoPlano != null) baoPlano.stop();
        if (valkey != null) valkey.stop();
        if (pg != null) pg.stop();
        if (net != null) net.close();
    }
}
