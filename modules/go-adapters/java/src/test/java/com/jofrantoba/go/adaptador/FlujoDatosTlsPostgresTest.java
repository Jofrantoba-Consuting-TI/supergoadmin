package com.jofrantoba.go.adaptador;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.FuenteDatosMultiTenant;
import com.jofrantoba.go.contracts.puerto.ProveedorCredencial;
import com.jofrantoba.go.cp.adaptador.AbridorConexion;
import com.jofrantoba.go.cp.adaptador.FuenteDatosMultiTenantJdbc;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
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
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Prueba el <b>transporte TLS</b> a PostgreSQL por el camino de la <b>Opción A</b>: los
 * parámetros TLS los añade el <b>borde</b> ({@link AbridorConexion}) a la URL "pelada" que
 * entrega el plan ({@code PlanConexion.jdbcUrl}), <b>sin</b> tocar el DTO {@link Descriptor}
 * ni el núcleo. Es el endurecimiento de {@code GO-19} para el motor del laboratorio.
 *
 * <p>Dos asertos, que es lo que convierte esto en una garantía y no en decoración:
 * <ul>
 *   <li><b>positivo</b>: con {@code verify-full} y la CA correcta, la sesión va <b>cifrada
 *       de verdad</b> ({@code pg_stat_ssl.ssl = true}, TLS 1.x) y la identidad del usuario
 *       final viaja sobre ese canal;</li>
 *   <li><b>negativo (fail-closed)</b>: con {@code verify-full} y una CA <b>incorrecta</b>, la
 *       apertura <b>falla</b> en vez de caer a texto claro.</li>
 * </ul>
 *
 * <p>El servidor se levanta con TLS generando certos de laboratorio al vuelo
 * ({@link CertificadosTlsLab}); nada se commitea. Requiere Docker ({@code assumeTrue}).
 */
class FlujoDatosTlsPostgresTest {

    /**
     * Arranca el contenedor con TLS: el entrypoint real de la imagen exige que la llave
     * privada sea legible por el usuario {@code postgres} y no por grupo/otros, así que se
     * copia a una ruta propia, se ajusta dueño/permisos y se exec-ea el entrypoint oficial
     * con {@code ssl=on}. Los ficheros llegan a {@code /certs-src} por copia (no bind-mount).
     */
    private static final String ARRANQUE_TLS = String.join("; ",
            "cp /certs-src/server.crt /var/lib/postgresql/server.crt",
            "cp /certs-src/server.key /var/lib/postgresql/server.key",
            "chown postgres:postgres /var/lib/postgresql/server.crt /var/lib/postgresql/server.key",
            "chmod 600 /var/lib/postgresql/server.key",
            "chmod 644 /var/lib/postgresql/server.crt",
            "exec docker-entrypoint.sh postgres"
                    + " -c ssl=on"
                    + " -c ssl_min_protocol_version=TLSv1.3" // GO-19: el servidor solo acepta 1.3
                    + " -c ssl_cert_file=/var/lib/postgresql/server.crt"
                    + " -c ssl_key_file=/var/lib/postgresql/server.key");

    @TempDir
    static Path certDir;

    private static CertificadosTlsLab.Material tls;
    private static GenericContainer<?> pg;
    private static Descriptor descriptor;
    private static ProveedorCredencial credencialLab;

    @BeforeAll
    static void arriba() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        tls = CertificadosTlsLab.generar(certDir);

        pg = new GenericContainer<>(DockerImageName.parse("postgres:16-alpine"))
                .withEnv("POSTGRES_USER", "postgres")
                .withEnv("POSTGRES_PASSWORD", "postgres")
                .withEnv("POSTGRES_DB", "appdb")
                .withExposedPorts(5432)
                .withCopyFileToContainer(
                        MountableFile.forHostPath(tls.serverCrt(), 0644), "/certs-src/server.crt")
                .withCopyFileToContainer(
                        MountableFile.forHostPath(tls.serverKey(), 0600), "/certs-src/server.key")
                .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("sh", "-ec", ARRANQUE_TLS))
                .waitingFor(Wait.forLogMessage(
                        ".*database system is ready to accept connections.*", 2));
        pg.start();

        // DTO SIN parámetros TLS: la política de transporte NO vive en el descriptor (Opción A).
        descriptor = new Descriptor("desc-tls", "empresa-a", "lectura", "POSTGRESQL",
                pg.getHost(), pg.getMappedPort(5432), "appdb", "SET_ROLE", "lab:no-aplica");
        credencialLab = d -> new CredencialEfimera(
                "postgres", "postgres".toCharArray(), "lease-lab", Instant.now().plusSeconds(3600));
    }

    @AfterAll
    static void abajo() {
        if (pg != null) {
            pg.stop();
        }
    }

    @Test
    void verify_full_con_ca_correcta_cifra_y_propaga_identidad() throws Exception {
        FuenteDatosMultiTenant fuente = fuenteCon(abridorTls("verify-full", tls.serverCrt()));
        try (Connection c = fuente.getConnection(concesion());
             Statement st = c.createStatement()) {

            // 1) el transporte va cifrado DE VERDAD (comprobado en el servidor, no por confianza).
            try (ResultSet rs = st.executeQuery(
                    "select ssl, version from pg_stat_ssl where pid = pg_backend_pid()")) {
                assertTrue(rs.next());
                assertTrue(rs.getBoolean("ssl"), "la sesión debe ir sobre TLS");
                assertEquals("TLSv1.3", rs.getString("version"),
                        "GO-19 exige TLS 1.3 exacto");
            }

            // 2) la identidad del usuario final viaja sobre el canal cifrado (RLS).
            try (ResultSet rs = st.executeQuery("select current_setting('go.usuario_final')")) {
                assertTrue(rs.next());
                assertEquals("ana@empresa-a", rs.getString(1));
            }
        }
    }

    @Test
    void verify_full_con_ca_incorrecta_falla_cerrado() {
        FuenteDatosMultiTenant fuente = fuenteCon(abridorTls("verify-full", tls.caIncorrecta()));

        // fail-closed: si no puede validar la cadena, NO negocia en claro: lanza.
        var ex = assertThrows(FuenteDatosMultiTenantJdbc.ResolucionDatasourceException.class,
                () -> fuente.getConnection(concesion()));

        StringBuilder cadena = new StringBuilder();
        for (Throwable t = ex; t != null; t = t.getCause()) {
            cadena.append(t).append(' ');
        }
        String motivo = cadena.toString().toLowerCase();
        assertTrue(motivo.contains("ssl") || motivo.contains("cert") || motivo.contains("pkix"),
                "el fallo debe ser de validación TLS, no otro: " + motivo);
    }

    // --- Opción A: el borde añade los parámetros TLS; el plan y el DTO quedan intactos. ---

    private static AbridorConexion abridorTls(String sslmode, Path rootCert) {
        return (urlBase, usuario, secreto) -> {
            String url = urlBase
                    + "?ssl=true&sslmode=" + sslmode
                    + "&sslrootcert=" + rootCert.toAbsolutePath();
            return DriverManager.getConnection(url, usuario, new String(secreto));
        };
    }

    private static FuenteDatosMultiTenant fuenteCon(AbridorConexion abridor) {
        var servicio = new ProcesoDatasource((e, r) -> Optional.of(descriptor), credencialLab);
        return new FuenteDatosMultiTenantJdbc(servicio, abridor, new PropagadorIdentidadPostgres());
    }

    private static Concesion concesion() {
        Instant ahora = Instant.now();
        return new Concesion("c-tls", "empresa-a", "lectura", "ana@empresa-a",
                ahora, ahora.plusSeconds(900));
    }
}
