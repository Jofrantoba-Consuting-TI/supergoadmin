package com.jofrantoba.go.adaptador;

import com.jofrantoba.go.adaptador.jdbc.FuenteDatosMultiTenantHikari;
import com.jofrantoba.go.adaptador.transporte.MaterialTlsBd;
import com.jofrantoba.go.adaptador.transporte.ModoTransporte;
import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.PropagadorIdentidad;
import com.jofrantoba.go.contracts.puerto.ProveedorCredencial;
import com.jofrantoba.go.contracts.puerto.RepositorioDescriptor;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadMysql;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadSqlServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Extiende la garantía "con y sin TLS" del canal de BD a los <b>tres motores</b>
 * (PostgreSQL · MySQL · SQL Server) por el <b>camino productivo</b>
 * ({@link FuenteDatosMultiTenantHikari} con política de transporte): para cada motor y cada
 * {@link ModoTransporte} se abre la conexión y se comprueba <b>contra el propio servidor</b> que
 * el canal va cifrado <b>si y solo si</b> la política lo pidió.
 *
 * <p>Cada servidor se levanta en <b>modo dual</b> (ofrece TLS 1.3 <i>y</i> acepta texto claro),
 * para que un mismo contenedor sirva ambos casos sin reinicios. La ortogonalidad de los canales
 * (Opción A: cada borde decide su transporte por separado) hace que, junto con las combinaciones
 * del flujo rector de {@link TransporteCombinacionesTest}, quede cubierta la matriz completa sin
 * multiplicar contenedores.
 */
class TransporteBdMotoresTest {

    private static final String PASS = CertificadosTlsLab.password();

    @TempDir
    static Path certDir;

    private static CertificadosTlsLab.Material tls;
    private static GenericContainer<?> pg;
    private static GenericContainer<?> mysql;
    private static GenericContainer<?> mssql;

    // --- arranques en modo DUAL (TLS 1.3 disponible, texto claro permitido) ---

    private static String arranquePg() {
        return String.join("; ",
                "cp /certs-src/server.crt /var/lib/postgresql/server.crt",
                "cp /certs-src/server.key /var/lib/postgresql/server.key",
                "chown postgres:postgres /var/lib/postgresql/server.crt /var/lib/postgresql/server.key",
                "chmod 600 /var/lib/postgresql/server.key",
                "chmod 644 /var/lib/postgresql/server.crt",
                "exec docker-entrypoint.sh postgres -c ssl=on -c ssl_min_protocol_version=TLSv1.3"
                        + " -c ssl_cert_file=/var/lib/postgresql/server.crt"
                        + " -c ssl_key_file=/var/lib/postgresql/server.key");
    }

    private static String arranqueMysql() {
        // Sin require_secure_transport: ofrece TLS 1.3 pero también acepta texto claro (modo dual).
        return String.join("; ",
                "mkdir -p /etc/mysql/certs",
                "cp /certs-src/server.crt /etc/mysql/certs/server.crt",
                "cp /certs-src/server.key /etc/mysql/certs/server.key",
                "chown -R mysql:mysql /etc/mysql/certs",
                "chmod 600 /etc/mysql/certs/server.key",
                "chmod 644 /etc/mysql/certs/server.crt",
                "exec docker-entrypoint.sh mysqld"
                        + " --default-authentication-plugin=mysql_native_password"
                        + " --tls-version=TLSv1.3"
                        + " --ssl-ca=/etc/mysql/certs/server.crt"
                        + " --ssl-cert=/etc/mysql/certs/server.crt"
                        + " --ssl-key=/etc/mysql/certs/server.key");
    }

    private static String arranqueMssql() {
        // forceencryption=0: el cliente decide (encrypt=strict cifra; encrypt=false va en claro). NO se
        // fija tlsprotocols=1.3 aquí: SQL Server cifra siempre el paquete de login y restringirlo a 1.3
        // rompería ese handshake para el cliente encrypt=false (que negocia una versión menor). La
        // exactitud TLS 1.3 (encrypt=strict/TDS 8.0) se prueba en FlujoDatosTlsSqlServerTest.
        return String.join("; ",
                "mkdir -p /var/opt/mssql/certs",
                "cp /certs-src/server.crt /var/opt/mssql/certs/server.crt",
                "cp /certs-src/server.key /var/opt/mssql/certs/server.key",
                "chown -R mssql:mssql /var/opt/mssql/certs",
                "chmod 600 /var/opt/mssql/certs/server.key",
                "chmod 644 /var/opt/mssql/certs/server.crt",
                "printf '[network]\\ntlscert = /var/opt/mssql/certs/server.crt\\n"
                        + "tlskey = /var/opt/mssql/certs/server.key\\nforceencryption = 0\\n'"
                        + " > /var/opt/mssql/mssql.conf",
                "chown mssql:mssql /var/opt/mssql/mssql.conf",
                "exec /usr/sbin/runuser -u mssql -- /opt/mssql/bin/sqlservr");
    }

    private static final String SA_PASS = "Str0ng!Passw0rd";

    @BeforeAll
    static void arriba() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        tls = CertificadosTlsLab.generar(certDir);

        pg = new GenericContainer<>(DockerImageName.parse("postgres:16-alpine"))
                .withEnv("POSTGRES_USER", "postgres").withEnv("POSTGRES_PASSWORD", "postgres")
                .withEnv("POSTGRES_DB", "appdb").withExposedPorts(5432)
                .withCopyFileToContainer(MountableFile.forHostPath(tls.serverCrt(), 0644), "/certs-src/server.crt")
                .withCopyFileToContainer(MountableFile.forHostPath(tls.serverKey(), 0600), "/certs-src/server.key")
                .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("sh", "-ec", arranquePg()))
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));
        pg.start();

        mysql = new GenericContainer<>(DockerImageName.parse("mysql:8.0"))
                .withEnv("MYSQL_ROOT_PASSWORD", "root").withEnv("MYSQL_ROOT_HOST", "%")
                .withEnv("MYSQL_DATABASE", "appdb").withExposedPorts(3306)
                .withCopyFileToContainer(MountableFile.forHostPath(tls.serverCrt(), 0644), "/certs-src/server.crt")
                .withCopyFileToContainer(MountableFile.forHostPath(tls.serverKey(), 0600), "/certs-src/server.key")
                .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("sh", "-ec", arranqueMysql()))
                .waitingFor(Wait.forLogMessage(".*ready for connections.*port: 3306.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(3)));
        mysql.start();

        mssql = new GenericContainer<>(DockerImageName.parse("mcr.microsoft.com/mssql/server:2025-latest"))
                .withEnv("ACCEPT_EULA", "Y").withEnv("MSSQL_SA_PASSWORD", SA_PASS).withExposedPorts(1433)
                .withCopyFileToContainer(MountableFile.forHostPath(tls.serverCrt(), 0644), "/certs-src/server.crt")
                .withCopyFileToContainer(MountableFile.forHostPath(tls.serverKey(), 0600), "/certs-src/server.key")
                .withCreateContainerCmdModifier(cmd -> cmd.withUser("root").withEntrypoint("sh", "-ec", arranqueMssql()))
                .waitingFor(Wait.forLogMessage(".*SQL Server is now ready for client connections.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(5)));
        mssql.start();
        esperarSaOperativo();  // el log "ready" precede a que 'sa' acepte login (anti-flaky bajo carga)
    }

    /** Espera a que el login de 'sa' sea operativo (poll), porque el log de readiness se adelanta. */
    private static void esperarSaOperativo() throws Exception {
        String urlSa = "jdbc:sqlserver://" + mssql.getHost() + ":" + mssql.getMappedPort(1433)
                + ";encrypt=false;trustServerCertificate=true";
        SQLException ultima = null;
        for (int i = 0; i < 40; i++) {
            try (Connection c = DriverManager.getConnection(urlSa, "sa", SA_PASS)) {
                return;
            } catch (SQLException e) {
                ultima = e;
                Thread.sleep(3000);
            }
        }
        throw ultima;
    }

    @AfterAll
    static void abajo() {
        if (mssql != null) mssql.stop();
        if (mysql != null) mysql.stop();
        if (pg != null) pg.stop();
    }

    static Stream<Arguments> motoresYModos() {
        return Stream.of(
                Arguments.of("POSTGRESQL", ModoTransporte.TLS),
                Arguments.of("POSTGRESQL", ModoTransporte.PLANO),
                Arguments.of("MYSQL", ModoTransporte.TLS),
                Arguments.of("MYSQL", ModoTransporte.PLANO),
                Arguments.of("SQLSERVER", ModoTransporte.TLS),
                Arguments.of("SQLSERVER", ModoTransporte.PLANO));
    }

    @ParameterizedTest(name = "{0} · {1}")
    @MethodSource("motoresYModos")
    void el_canal_de_bd_va_cifrado_sii_la_politica_lo_pide(String motor, ModoTransporte modo) throws Exception {
        Descriptor d = descriptor(motor);
        MaterialTlsBd material = modo.esTls() ? materialTls(motor) : null;
        RepositorioDescriptor repo = (e, r) -> Optional.of(d);

        try (var fuente = new FuenteDatosMultiTenantHikari(
                repo, credencial(motor), propagador(motor), 2, modo, material);
             Connection c = fuente.getConnection(concesion());
             Statement st = c.createStatement()) {

            boolean cifrado = canalCifrado(motor, st);
            if (modo.esTls()) {
                assertTrue(cifrado, motor + " en TLS debe ir cifrado");
            } else {
                assertFalse(cifrado, motor + " en PLANO no debe ir cifrado");
            }

            // Liveness: la conexión (con identidad ya propagada por el propagador) responde.
            try (ResultSet rs = st.executeQuery("SELECT 1")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
            }
        }
    }

    // --- cifrado efectivo comprobado contra cada motor ---

    private boolean canalCifrado(String motor, Statement st) throws Exception {
        return switch (motor) {
            case "POSTGRESQL" -> {
                try (ResultSet rs = st.executeQuery(
                        "select ssl from pg_stat_ssl where pid = pg_backend_pid()")) {
                    yield rs.next() && rs.getBoolean("ssl");
                }
            }
            case "MYSQL" -> {
                try (ResultSet rs = st.executeQuery("SHOW SESSION STATUS LIKE 'Ssl_version'")) {
                    yield rs.next() && rs.getString("Value") != null && !rs.getString("Value").isEmpty();
                }
            }
            case "SQLSERVER" -> {
                try (ResultSet rs = st.executeQuery(
                        "SELECT encrypt_option FROM sys.dm_exec_connections WHERE session_id = @@SPID")) {
                    yield rs.next() && "TRUE".equalsIgnoreCase(rs.getString(1));
                }
            }
            default -> throw new IllegalArgumentException(motor);
        };
    }

    // --- cableado por motor (credencial estática de laboratorio; el foco es el transporte) ---

    private static Descriptor descriptor(String motor) {
        return switch (motor) {
            case "POSTGRESQL" -> new Descriptor("d", "empresa-a", "lectura", "POSTGRESQL",
                    pg.getHost(), pg.getMappedPort(5432), "appdb", "SET_ROLE", "lab:no-aplica");
            case "MYSQL" -> new Descriptor("d", "empresa-a", "lectura", "MYSQL",
                    mysql.getHost(), mysql.getMappedPort(3306), "appdb", "SET_SESSION_VAR", "lab:no-aplica");
            case "SQLSERVER" -> new Descriptor("d", "empresa-a", "lectura", "SQLSERVER",
                    mssql.getHost(), mssql.getMappedPort(1433), "master", "SESSION_CONTEXT", "lab:no-aplica");
            default -> throw new IllegalArgumentException(motor);
        };
    }

    private static MaterialTlsBd materialTls(String motor) {
        return switch (motor) {
            case "POSTGRESQL" -> MaterialTlsBd.postgres(tls.serverCrt());
            case "MYSQL" -> MaterialTlsBd.mysql(tls.truststore(), PASS);
            case "SQLSERVER" -> MaterialTlsBd.sqlServer(tls.truststore(), PASS, mssql.getHost());
            default -> throw new IllegalArgumentException(motor);
        };
    }

    private static ProveedorCredencial credencial(String motor) {
        // Array FRESCO por llamada: FuenteDinamicaDataSource hace cred.limpiar() (zera el secreto)
        // tras abrir cada conexión física del pool; reutilizar un char[] dejaría en blanco las siguientes.
        return switch (motor) {
            case "POSTGRESQL" -> d -> new CredencialEfimera(
                    "postgres", "postgres".toCharArray(), "lease-lab", Instant.now().plusSeconds(3600));
            case "MYSQL" -> d -> new CredencialEfimera(
                    "root", "root".toCharArray(), "lease-lab", Instant.now().plusSeconds(3600));
            case "SQLSERVER" -> d -> new CredencialEfimera(
                    "sa", SA_PASS.toCharArray(), "lease-lab", Instant.now().plusSeconds(3600));
            default -> throw new IllegalArgumentException(motor);
        };
    }

    private static PropagadorIdentidad propagador(String motor) {
        return switch (motor) {
            case "POSTGRESQL" -> new PropagadorIdentidadPostgres();
            case "MYSQL" -> new PropagadorIdentidadMysql();
            case "SQLSERVER" -> new PropagadorIdentidadSqlServer();
            default -> throw new IllegalArgumentException(motor);
        };
    }

    private static Concesion concesion() {
        Instant ahora = Instant.now();
        return new Concesion("c", "empresa-a", "lectura", "ana@empresa-a", ahora, ahora.plusSeconds(900));
    }
}
