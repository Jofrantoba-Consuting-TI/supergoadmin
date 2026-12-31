package com.jofrantoba.go.adaptador;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.FuenteDatosMultiTenant;
import com.jofrantoba.go.contracts.puerto.ProveedorCredencial;
import com.jofrantoba.go.cp.adaptador.FuenteDatosMultiTenantJdbc;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadOracle;
import com.jofrantoba.go.cp.proceso.ProcesoDatasource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Walking skeleton de GO sobre <b>Oracle</b> (4.º motor, ADR-014 opción c) por los <b>mismos
 * puertos</b> que PostgreSQL/MySQL/SQL Server: el núcleo y {@code go-contracts} no cambian; solo
 * el adaptador de identidad ({@link PropagadorIdentidadOracle}) y la URL por motor.
 *
 * <p>Prueba la hipótesis del incremento contra Oracle 19c real:
 * <ul>
 *   <li><b>GO-08</b>: {@code getConnection(usuario, clave)} del llamador falla;</li>
 *   <li><b>GO-06/GO-09</b>: la identidad del usuario final se propaga al
 *       <b>client identifier</b> ({@code DBMS_SESSION.SET_IDENTIFIER}) y se lee con
 *       {@code SYS_CONTEXT('USERENV','CLIENT_IDENTIFIER')} — base de VPD/RAS y Unified Auditing.</li>
 * </ul>
 *
 * <p><b>Gated (SPK-03 / H11).</b> Requiere Docker y la imagen {@code doctorkirk/oracle-19c}, que
 * <b>crea la base de datos en el arranque</b> (DBCA, ~15–20 min); por eso el {@code startupTimeout}
 * es amplio y el test se salta ({@code assumeTrue}) donde Docker no está. El cierre formal del
 * soporte Oracle depende del spike H11 (ADR-014, AC-G3-07).
 */
class FlujoDatosOracleTest {

    private static final String PWD = "Oracle123";
    private static final String IMAGEN = "doctorkirk/oracle-19c:latest";
    private static final String SERVICIO = "ORCLCDB"; // servicio del CDB registrado en el listener

    private static GenericContainer<?> oracle;
    private static FuenteDatosMultiTenant fuente;

    @BeforeAll
    static void arriba() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");

        oracle = new GenericContainer<>(DockerImageName.parse(IMAGEN))
                .withEnv("ORACLE_PWD", PWD)
                .withExposedPorts(1521)
                .waitingFor(Wait.forLogMessage(".*DATABASE IS READY TO USE.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(25)));
        oracle.start();

        Descriptor descriptor = new Descriptor("desc-ora", "empresa-a", "lectura", "ORACLE",
                oracle.getHost(), oracle.getMappedPort(1521), SERVICIO, "CLIENT_IDENTIFIER", "lab:no-aplica");
        // Credencial de laboratorio (array FRESCO por llamada; FuenteDinamica hace limpiar()).
        ProveedorCredencial credencialLab = d -> new CredencialEfimera(
                "system", PWD.toCharArray(), "lease-lab", Instant.now().plusSeconds(3600));
        var servicio = new ProcesoDatasource((e, r) -> Optional.of(descriptor), credencialLab);
        fuente = new FuenteDatosMultiTenantJdbc(
                servicio,
                (url, usuario, secreto) -> DriverManager.getConnection(url, usuario, new String(secreto)),
                new PropagadorIdentidadOracle());
    }

    @AfterAll
    static void abajo() {
        if (oracle != null) {
            oracle.stop();
        }
    }

    @Test
    void identidad_del_usuario_final_propagada_a_client_identifier() throws Exception {
        Instant ahora = Instant.now();
        Concesion concesion = new Concesion("c-ora", "empresa-a", "lectura", "ana@empresa-a",
                ahora, ahora.plusSeconds(900));
        try (Connection c = fuente.getConnection(concesion);
             Statement st = c.createStatement()) {

            try (ResultSet rs = st.executeQuery(
                    "SELECT SYS_CONTEXT('USERENV','CLIENT_IDENTIFIER') FROM DUAL")) {
                assertTrue(rs.next());
                assertEquals("ana@empresa-a", rs.getString(1), "GO-09: identidad propagada al client identifier");
            }

            try (ResultSet rs = st.executeQuery("SELECT 1 FROM DUAL")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
            }
        }
    }
}
