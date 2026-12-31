package com.jofrantoba.go.adaptador;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.FuenteDatosMultiTenant;
import com.jofrantoba.go.contracts.puerto.ProveedorCredencial;
import com.jofrantoba.go.cp.adaptador.AbridorConexion;
import com.jofrantoba.go.cp.adaptador.FuenteDatosMultiTenantJdbc;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadSqlServer;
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
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * <b>SPK-04</b> ejecutado por el camino Java/G1: SQL Server <b>2025</b> con <b>cert de servidor
 * propio</b> (vía {@code mssql.conf}), <b>TLS 1.3 forzado en el servidor</b> ({@code tlsprotocols = 1.3})
 * y conexión <b>{@code encrypt=strict} (TDS 8.0)</b> con <b>cadena verificada</b>.
 *
 * <p><b>Hallazgo de SPK-04:</b> se requiere <b>SQL Server 2025</b>. En <b>SQL Server 2022 sobre
 * Linux</b>, TDS 8.0 strict y TLS 1.3 <b>no están soportados</b> (el servidor acepta
 * {@code tlsprotocols=1.3} pero no tiene ciphersuites de 1.3, y rechaza las conexiones strict —
 * verificado: {@code encrypt=true}/TDS 7.4 conecta, {@code encrypt=strict} corta el handshake).
 * 2025 sí trae las ciphersuites {@code TLS_AES_*}/{@code TLS_CHACHA20_*}.
 *
 * <p>Se levanta el contenedor como root solo para ajustar dueño/permisos del cert y escribir
 * {@code mssql.conf}, y se baja a {@code mssql} con {@code runuser} para arrancar {@code sqlservr}
 * (SQL Server no corre como root). La prueba de que es TLS <b>1.3 exacto</b> es doble y directa:
 * <ol>
 *   <li>el propio SQL Server registra al arrancar <i>«Allowed TLS protocol versions are ['1.3']»</i>
 *       — se comprueba contra {@code getLogs()}: el servidor <b>solo</b> ofrece 1.3 (mismo enforcement que
 *       {@code ssl_min_protocol_version} en PostgreSQL y {@code --tls-version} en MySQL);</li>
 *   <li>la conexión {@code encrypt=strict} con cadena verificada <b>tiene éxito</b> contra ese
 *       servidor 1.3-only, luego negoció 1.3.</li>
 * </ol>
 *
 * <p>Pruebas:
 * <ul>
 *   <li><b>servidor 1.3-only</b>: el log confirma {@code ['1.3']};</li>
 *   <li><b>stack GO sobre strict</b>: {@code encrypt=strict} + truststore + {@code hostNameInCertificate}
 *       por la Opción A → conexión cifrada ({@code encrypt_option='TRUE'}) e identidad propagada;</li>
 *   <li><b>negativo (fail-closed)</b>: {@code encrypt=strict} con truststore <b>incorrecto</b> →
 *       la validación falla, no cae a texto claro.</li>
 * </ul>
 *
 * <p>El spike análogo del <b>sidecar C# (NativeAOT)</b> sigue siendo su propio trabajo de G2; esto
 * de-arriesga el mismo handshake (TDS 8.0 / TLS 1.3 contra SQL Server 2022) desde el cliente Java.
 */
class FlujoDatosTlsSqlServerTest {

    private static final String SA_PASS = "Str0ng!Passw0rd";

    /** Arranca como root: fija cert/permisos + mssql.conf (TLS 1.3) y baja a mssql para lanzar SQL Server. */
    private static final String ARRANQUE_TLS = String.join("; ",
            "mkdir -p /var/opt/mssql/certs",
            "cp /certs-src/server.crt /var/opt/mssql/certs/server.crt",
            "cp /certs-src/server.key /var/opt/mssql/certs/server.key",
            "chown -R mssql:mssql /var/opt/mssql/certs",
            "chmod 600 /var/opt/mssql/certs/server.key",
            "chmod 644 /var/opt/mssql/certs/server.crt",
            "printf '[network]\\ntlscert = /var/opt/mssql/certs/server.crt\\n"
                    + "tlskey = /var/opt/mssql/certs/server.key\\ntlsprotocols = 1.3\\nforceencryption = 1\\n'"
                    + " > /var/opt/mssql/mssql.conf",
            "chown mssql:mssql /var/opt/mssql/mssql.conf",
            "exec /usr/sbin/runuser -u mssql -- /opt/mssql/bin/sqlservr");

    @TempDir
    static Path certDir;

    private static CertificadosTlsLab.Material tls;
    private static GenericContainer<?> mssql;
    private static String host;
    private static int puerto;
    private static Descriptor descriptor;
    private static ProveedorCredencial credencialSa;

    private static final Concesion CONCESION = new Concesion(
            "c-tls", "empresa-a", "lectura", "ana@empresa-a",
            Instant.now(), Instant.now().plusSeconds(1800));

    @BeforeAll
    static void arriba() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        tls = CertificadosTlsLab.generar(certDir);

        mssql = new GenericContainer<>(DockerImageName.parse("mcr.microsoft.com/mssql/server:2025-latest"))
                .withEnv("ACCEPT_EULA", "Y")
                .withEnv("MSSQL_SA_PASSWORD", SA_PASS)
                .withExposedPorts(1433)
                .withCopyFileToContainer(
                        MountableFile.forHostPath(tls.serverCrt(), 0644), "/certs-src/server.crt")
                .withCopyFileToContainer(
                        MountableFile.forHostPath(tls.serverKey(), 0600), "/certs-src/server.key")
                .withCreateContainerCmdModifier(cmd -> cmd.withUser("root")
                        .withEntrypoint("sh", "-ec", ARRANQUE_TLS))
                .waitingFor(Wait.forLogMessage(".*SQL Server is now ready for client connections.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(5)));
        mssql.start();
        host = mssql.getHost();
        puerto = mssql.getMappedPort(1433);
        esperarSaOperativo();

        // DTO SIN parámetros TLS (Opción A). Prueba de transporte: base 'master'.
        descriptor = new Descriptor("desc-tls", "empresa-a", "lectura", "SQLSERVER",
                host, puerto, "master", "SESSION_CONTEXT", "lab:no-aplica");
        credencialSa = d -> new CredencialEfimera(
                "sa", SA_PASS.toCharArray(), "lease-lab", Instant.now().plusSeconds(3600));
    }

    @AfterAll
    static void abajo() {
        if (mssql != null) {
            mssql.stop();
        }
    }

    @Test
    void el_servidor_solo_ofrece_tls13() {
        // GO-19 exige TLS 1.3 exacto: el propio SQL Server registra que solo permite 1.3.
        assertTrue(mssql.getLogs().contains("Allowed TLS protocol versions are ['1.3']"),
                "el servidor debe estar restringido a TLS 1.3 (tlsprotocols=1.3)");
    }

    @Test
    void encrypt_strict_cifra_el_canal_y_propaga_identidad() throws Exception {
        FuenteDatosMultiTenant fuente = fuenteCon(abridorStrict(tls.truststore()));
        try (Connection c = fuente.getConnection(CONCESION);
             Statement st = c.createStatement()) {

            // strict con cadena verificada contra un servidor 1.3-only => la sesión es TLS 1.3.
            try (ResultSet rs = st.executeQuery(
                    "SELECT encrypt_option FROM sys.dm_exec_connections WHERE session_id = @@SPID")) {
                assertTrue(rs.next());
                assertEquals("TRUE", rs.getString(1), "la conexión strict debe ir cifrada (TDS 8.0)");
            }
            try (ResultSet rs = st.executeQuery(
                    "SELECT CAST(SESSION_CONTEXT(N'go_usuario_final') AS NVARCHAR(128))")) {
                assertTrue(rs.next());
                assertEquals("ana@empresa-a", rs.getString(1));
            }
        }
    }

    @Test
    void encrypt_strict_con_truststore_incorrecto_falla_cerrado() {
        FuenteDatosMultiTenant fuente = fuenteCon(abridorStrict(tls.truststoreIncorrecta()));

        var ex = assertThrows(FuenteDatosMultiTenantJdbc.ResolucionDatasourceException.class,
                () -> fuente.getConnection(CONCESION));

        StringBuilder cadena = new StringBuilder();
        for (Throwable t = ex; t != null; t = t.getCause()) {
            cadena.append(t).append(' ');
        }
        String motivo = cadena.toString().toLowerCase();
        assertTrue(motivo.contains("ssl") || motivo.contains("cert") || motivo.contains("pkix")
                        || motivo.contains("trust") || motivo.contains("encryption"),
                "el fallo debe ser de validación TLS, no otro: " + motivo);
    }

    // --- Opción A: el borde añade los parámetros TLS (TDS 8.0 strict + truststore); el DTO queda intacto. ---

    private static AbridorConexion abridorStrict(Path truststore) {
        return (urlBase, usuario, secreto) -> {
            String url = urlBase
                    + ";encrypt=strict"
                    + ";trustStoreType=PKCS12"
                    + ";trustStore=" + truststore.toAbsolutePath()
                    + ";trustStorePassword=" + CertificadosTlsLab.password()
                    + ";hostNameInCertificate=" + host;
            return DriverManager.getConnection(url, usuario, new String(secreto));
        };
    }

    private static FuenteDatosMultiTenant fuenteCon(AbridorConexion abridor) {
        var servicio = new ProcesoDatasource((e, r) -> Optional.of(descriptor), credencialSa);
        return new FuenteDatosMultiTenantJdbc(servicio, abridor, new PropagadorIdentidadSqlServer());
    }

    /** El SA tarda unos segundos tras el log de "ready"; reintentamos por strict (servidor 1.3-only). */
    private static void esperarSaOperativo() throws Exception {
        String urlSa = "jdbc:sqlserver://" + host + ":" + puerto
                + ";encrypt=strict;trustStoreType=PKCS12"
                + ";trustStore=" + tls.truststore().toAbsolutePath()
                + ";trustStorePassword=" + CertificadosTlsLab.password()
                + ";hostNameInCertificate=" + host;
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
}
