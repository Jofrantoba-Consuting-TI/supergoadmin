package com.jofrantoba.go.adaptador;

import com.jofrantoba.go.adaptador.jdbc.FuenteDatosMultiTenantHikari;
import com.jofrantoba.go.adaptador.transporte.BordeOpenBao;
import com.jofrantoba.go.adaptador.transporte.BordeValkey;
import com.jofrantoba.go.adaptador.transporte.MaterialTlsBd;
import com.jofrantoba.go.adaptador.transporte.ModoTransporte;
import com.jofrantoba.go.adaptador.transporte.PoliticaTransporte;
import com.jofrantoba.go.adaptador.valkey.RegistroConcesionValkey;
import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.ProveedorCredencial;
import com.jofrantoba.go.contracts.puerto.RepositorioDescriptor;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.DockerClientFactory;

import javax.net.ssl.SSLContext;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Prueba que el flujo rector (Valkey · OpenBao · BD) funciona con el transporte de cada canal
 * elegido de forma <b>independiente</b> —TLS o PLANO— en cualquier combinación, por los
 * <b>bordes de producción</b> ({@link BordeValkey}, {@link BordeOpenBao},
 * {@link FuenteDatosMultiTenantHikari} con política de transporte). Es la garantía de "con y sin
 * TLS, mezclado por componente": nacemos seguros, pero una empresa sin infra TLS puede integrar.
 *
 * <p>Para cada {@link PoliticaTransporte} de la matriz se cablea GO al endpoint que corresponde
 * (Valkey plano/tls, OpenBao http/https, PostgreSQL con/sin SSL) y se ejercita el flujo completo:
 * resolver la concesión en Valkey → obtener credencial dinámica de OpenBao → abrir la conexión y
 * propagar la identidad. Además se comprueba contra el servidor que el canal de BD va cifrado
 * <b>si y solo si</b> la política lo pidió ({@code pg_stat_ssl}).
 */
class TransporteCombinacionesTest {

    private static final byte[] K_INDEX = "indice-lab-32-bytes-xxxxxxxxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final byte[] K_SEAL = "sello-lab-32-bytes-aes256-xxxxxx".getBytes(StandardCharsets.UTF_8);

    @TempDir
    static Path certDir;

    private static InfraLab infra;

    @BeforeAll
    static void arriba() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        infra = new InfraLab(certDir);
    }

    @AfterAll
    static void abajo() {
        if (infra != null) {
            infra.close();
        }
    }

    /** Matriz representativa: all-PLANO, all-TLS y dos mixtos que cruzan cada canal en ambos estados. */
    static Stream<Arguments> combinaciones() {
        return Stream.of(
                Arguments.of("todo-PLANO", PoliticaTransporte.enClaro()),
                Arguments.of("todo-TLS", PoliticaTransporte.segura()),
                Arguments.of("BD-sin-TLS (empresa sin infra)", PoliticaTransporte.segura().sinTlsBd()),
                Arguments.of("BD-TLS·Valkey-PLANO·Bao-TLS",
                        new PoliticaTransporte(ModoTransporte.TLS, ModoTransporte.PLANO, ModoTransporte.TLS)),
                Arguments.of("BD-PLANO·Valkey-TLS·Bao-PLANO",
                        new PoliticaTransporte(ModoTransporte.PLANO, ModoTransporte.TLS, ModoTransporte.PLANO)));
    }

    @ParameterizedTest(name = "[{0}]")
    @MethodSource("combinaciones")
    void flujo_rector_funciona_en_cualquier_combinacion(String etiqueta, PoliticaTransporte pol) throws Exception {
        // --- Canal Valkey (plano o tls, según política) ---
        int puertoValkey = pol.valkey().esTls() ? infra.valkeyPuertoTls() : infra.valkeyPuertoPlano();
        SSLContext ctxValkey = pol.valkey().esTls() ? infra.sslContextValkey() : null;

        try (var jedis = BordeValkey.crear(infra.valkeyHost(), puertoValkey, pol.valkey(), ctxValkey)) {
            var registro = new RegistroConcesionValkey(jedis, K_INDEX, K_SEAL, "go:concesion:");
            Instant ahora = Instant.now();
            Concesion emitida = new Concesion("c-combo", InfraLab.EMPRESA, InfraLab.ROL, "ana@empresa-a",
                    ahora, ahora.plusSeconds(900));
            registro.guardar(emitida, "tok-combo", Duration.ofSeconds(120));
            Optional<Concesion> resuelta = registro.resolver("tok-combo");
            assertTrue(resuelta.isPresent(), "la concesión debe resolverse sobre Valkey (" + etiqueta + ")");

            // --- Canal OpenBao (http o https, según política) ---
            ProveedorCredencial proveedor = pol.openbao().esTls()
                    ? BordeOpenBao.crear(infra.baoHostTls(), infra.baoPuertoTls(), InfraLab.TOKEN,
                            ModoTransporte.TLS, infra.sslContextOpenBao(), Duration.ofSeconds(10))
                    : BordeOpenBao.crear(infra.baoHostPlano(), infra.baoPuertoPlano(), InfraLab.TOKEN,
                            ModoTransporte.PLANO, null, Duration.ofSeconds(10));

            // --- Canal BD (con o sin SSL, según política) ---
            Descriptor descriptor = new Descriptor("desc-combo", InfraLab.EMPRESA, InfraLab.ROL, "POSTGRESQL",
                    infra.pgHost(), infra.pgPuerto(), "appdb", "SET_ROLE",
                    "openbao:database/creds/rol-empresa-a");
            RepositorioDescriptor repo = (e, r) -> Optional.of(descriptor);
            MaterialTlsBd materialBd = pol.bd().esTls() ? infra.materialBdPostgres() : null;

            try (var fuente = new FuenteDatosMultiTenantHikari(
                    repo, proveedor, new PropagadorIdentidadPostgres(), 2, pol.bd(), materialBd);
                 Connection c = fuente.getConnection(resuelta.get());
                 Statement st = c.createStatement()) {

                // El transporte de BD va cifrado si y solo si la política lo pidió.
                try (ResultSet rs = st.executeQuery(
                        "select ssl, version from pg_stat_ssl where pid = pg_backend_pid()")) {
                    assertTrue(rs.next());
                    if (pol.bd().esTls()) {
                        assertTrue(rs.getBoolean("ssl"), "BD en TLS debe ir cifrada (" + etiqueta + ")");
                        assertEquals("TLSv1.3", rs.getString("version"), "GO-19 exige TLS 1.3 (" + etiqueta + ")");
                    } else {
                        assertFalse(rs.getBoolean("ssl"), "BD en PLANO no debe ir cifrada (" + etiqueta + ")");
                    }
                }

                // Credencial dinámica (no admin) y la identidad del usuario final propagada.
                try (ResultSet rs = st.executeQuery("select current_user, current_setting('go.usuario_final')")) {
                    assertTrue(rs.next());
                    assertNotEquals("postgres", rs.getString(1), "debe ser usuario efímero (" + etiqueta + ")");
                    assertEquals("ana@empresa-a", rs.getString(2), "identidad propagada (" + etiqueta + ")");
                }

                // La consulta respeta el rol concedido.
                try (ResultSet rs = st.executeQuery("select count(*) from t_demo")) {
                    assertTrue(rs.next());
                    assertEquals(1, rs.getInt(1));
                }
            }
        }
    }
}
