package com.jofrantoba.go.adaptador;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.FuenteDatosMultiTenant;
import com.jofrantoba.go.contracts.puerto.ProveedorCredencial;
import com.jofrantoba.go.cp.adaptador.AbridorConexion;
import com.jofrantoba.go.cp.adaptador.FuenteDatosMultiTenantJdbc;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadMysql;
import com.jofrantoba.go.cp.proceso.ProcesoDatasource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Transporte TLS a <b>MySQL 8</b> por la <b>Opción A</b> (el borde {@link AbridorConexion}
 * añade los parámetros TLS; el DTO {@link Descriptor} y el núcleo no cambian), mismo patrón
 * que {@code FlujoDatosTlsPostgresTest}.
 *
 * <p>El servidor se levanta con <b>CA propia</b> y {@code require_secure_transport=ON}. El
 * driver de MySQL verifica contra un <b>truststore PKCS12</b> (no un PEM), por eso se usa
 * {@code trustCertificateKeyStoreUrl}.
 * <ul>
 *   <li><b>positivo</b>: {@code sslMode=VERIFY_IDENTITY} + truststore correcto → sesión cifrada
 *       ({@code Ssl_version = TLSv1.x}) y la identidad del usuario final propagada sobre el canal;</li>
 *   <li><b>negativo (fail-closed)</b>: {@code VERIFY_IDENTITY} + truststore <b>incorrecto</b> →
 *       la apertura falla, no cae a texto claro.</li>
 * </ul>
 */
class FlujoDatosTlsMysqlTest {

    /** Copia los certos a una ruta legible por el usuario {@code mysql} y arranca con TLS obligatorio. */
    private static final String ARRANQUE_TLS = String.join("; ",
            "mkdir -p /etc/mysql/certs",
            "cp /certs-src/server.crt /etc/mysql/certs/server.crt",
            "cp /certs-src/server.key /etc/mysql/certs/server.key",
            "chown -R mysql:mysql /etc/mysql/certs",
            "chmod 600 /etc/mysql/certs/server.key",
            "chmod 644 /etc/mysql/certs/server.crt",
            "exec docker-entrypoint.sh mysqld"
                    + " --default-authentication-plugin=mysql_native_password"
                    + " --require_secure_transport=ON"
                    + " --tls-version=TLSv1.3" // GO-19: el servidor solo ofrece 1.3
                    + " --ssl-ca=/etc/mysql/certs/server.crt"
                    + " --ssl-cert=/etc/mysql/certs/server.crt"
                    + " --ssl-key=/etc/mysql/certs/server.key");

    @TempDir
    static Path certDir;

    private static CertificadosTlsLab.Material tls;
    private static GenericContainer<?> mysql;
    private static Descriptor descriptor;
    private static ProveedorCredencial credencialLab;

    private static final Concesion CONCESION = new Concesion(
            "c-tls", "empresa-a", "lectura", "ana@empresa-a",
            Instant.now(), Instant.now().plusSeconds(1800));

    @BeforeAll
    static void arriba() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        tls = CertificadosTlsLab.generar(certDir);

        mysql = new GenericContainer<>(DockerImageName.parse("mysql:8.0"))
                .withEnv("MYSQL_ROOT_PASSWORD", "root")
                .withEnv("MYSQL_ROOT_HOST", "%")
                .withEnv("MYSQL_DATABASE", "appdb")
                .withExposedPorts(3306)
                .withCopyFileToContainer(
                        MountableFile.forHostPath(tls.serverCrt(), 0644), "/certs-src/server.crt")
                .withCopyFileToContainer(
                        MountableFile.forHostPath(tls.serverKey(), 0600), "/certs-src/server.key")
                .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("sh", "-ec", ARRANQUE_TLS))
                .waitingFor(Wait.forLogMessage(".*ready for connections.*port: 3306.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(3)));
        mysql.start();

        // DTO SIN parámetros TLS (Opción A).
        descriptor = new Descriptor("desc-tls", "empresa-a", "lectura", "MYSQL",
                mysql.getHost(), mysql.getMappedPort(3306), "appdb", "SET_SESSION_VAR", "lab:no-aplica");
        credencialLab = d -> new CredencialEfimera(
                "root", "root".toCharArray(), "lease-lab", Instant.now().plusSeconds(3600));
    }

    @AfterAll
    static void abajo() {
        if (mysql != null) {
            mysql.stop();
        }
    }

    @Test
    void verify_identity_con_ca_correcta_cifra_y_propaga_identidad() throws Exception {
        FuenteDatosMultiTenant fuente = fuenteCon(abridorTls("VERIFY_IDENTITY", tls.truststore()));
        try (Connection c = fuente.getConnection(CONCESION);
             Statement st = c.createStatement()) {

            // 1) el transporte va cifrado DE VERDAD (comprobado en el servidor).
            try (ResultSet rs = st.executeQuery("SHOW SESSION STATUS LIKE 'Ssl_version'")) {
                assertTrue(rs.next());
                assertEquals("TLSv1.3", rs.getString("Value"), "GO-19 exige TLS 1.3 exacto");
            }
            // 2) la identidad del usuario final viaja sobre el canal cifrado.
            try (ResultSet rs = st.executeQuery("SELECT @go_usuario_final")) {
                assertTrue(rs.next());
                assertEquals("ana@empresa-a", rs.getString(1));
            }
        }
    }

    @Test
    void verify_identity_con_truststore_incorrecto_falla_cerrado() {
        FuenteDatosMultiTenant fuente = fuenteCon(abridorTls("VERIFY_IDENTITY", tls.truststoreIncorrecta()));

        var ex = assertThrows(FuenteDatosMultiTenantJdbc.ResolucionDatasourceException.class,
                () -> fuente.getConnection(CONCESION));

        StringBuilder cadena = new StringBuilder();
        for (Throwable t = ex; t != null; t = t.getCause()) {
            cadena.append(t).append(' ');
        }
        String motivo = cadena.toString().toLowerCase();
        assertTrue(motivo.contains("ssl") || motivo.contains("cert") || motivo.contains("pkix"),
                "el fallo debe ser de validación TLS, no otro: " + motivo);
    }

    // --- Opción A: el borde añade los parámetros TLS (truststore PKCS12); el plan queda intacto. ---

    private static AbridorConexion abridorTls(String sslMode, Path truststore) {
        return (urlBase, usuario, secreto) -> {
            String url = urlBase
                    + "?sslMode=" + sslMode
                    + "&enabledTLSProtocols=TLSv1.3" // GO-19: el cliente solo habilita 1.3
                    + "&trustCertificateKeyStoreType=PKCS12"
                    + "&trustCertificateKeyStoreUrl=file:" + truststore.toAbsolutePath()
                    + "&trustCertificateKeyStorePassword=" + CertificadosTlsLab.password();
            return DriverManager.getConnection(url, usuario, new String(secreto));
        };
    }

    private static FuenteDatosMultiTenant fuenteCon(AbridorConexion abridor) {
        var servicio = new ProcesoDatasource((e, r) -> Optional.of(descriptor), credencialLab);
        return new FuenteDatosMultiTenantJdbc(servicio, abridor, new PropagadorIdentidadMysql());
    }
}
