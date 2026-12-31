package com.jofrantoba.go.sdk;

import com.jofrantoba.go.adaptador.jdbc.FuenteDatosMultiTenantHikari;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.FuenteDatosMultiTenant;
import com.jofrantoba.go.contracts.puerto.ProveedorCredencial;
import com.jofrantoba.go.contracts.puerto.RepositorioDescriptor;
import com.jofrantoba.go.cp.adaptador.ListaRevocacionEnMemoria;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
import com.jofrantoba.go.cp.adaptador.PublicadorAuditoriaEnMemoria;
import com.jofrantoba.go.cp.adaptador.RegistroConcesionCifradoEnMemoria;
import com.jofrantoba.go.cp.adaptador.RepositorioPoliticaEnMemoria;
import com.jofrantoba.go.cp.proceso.AutorizarOperacion;
import com.jofrantoba.go.cp.proceso.ProcesoAuditoria;
import com.jofrantoba.go.cp.proceso.ProcesoConcesion;
import com.jofrantoba.go.cp.proceso.RevocarAcceso;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Costura completa del SDK contra PostgreSQL real (Testcontainers): la fachada {@link ClienteGo}
 * cableada con el <b>pool real</b> (HikariCP) y el propagador real abre una sesión y entrega una
 * conexión con identidad del usuario final, sin que la app vea secretos. Se auto-aborta sin Docker.
 */
class FlujoFachadaE2ETest {

    private static final byte[] K_INDEX = "indice-lab-32-bytes-xxxxxxxxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final byte[] K_SEAL = "sello-lab-32-bytes-aes256-xxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final byte[] K_AUDIT = "clave-cadena-lab-32-bytes-xxxxxx".getBytes(StandardCharsets.UTF_8);

    private static GenericContainer<?> pg;

    @BeforeAll
    static void arriba() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        pg = new GenericContainer<>(DockerImageName.parse("postgres:16-alpine"))
                .withEnv("POSTGRES_USER", "postgres")
                .withEnv("POSTGRES_PASSWORD", "postgres")
                .withEnv("POSTGRES_DB", "appdb")
                .withExposedPorts(5432)
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));
        pg.start();
    }

    @AfterAll
    static void abajo() {
        if (pg != null) pg.stop();
    }

    private record Cableado(ClienteGo cliente, FuenteDatosMultiTenantHikari fuente, PublicadorAuditoriaEnMemoria pub) {
    }

    private static Cableado cablear() {
        RegistroConcesionCifradoEnMemoria registro = new RegistroConcesionCifradoEnMemoria(K_INDEX, K_SEAL);
        ListaRevocacionEnMemoria revocaciones = new ListaRevocacionEnMemoria();
        ProcesoConcesion concesiones = new ProcesoConcesion(registro, revocaciones);

        Descriptor d = new Descriptor("d1", "empresa-a", "lectura", "POSTGRESQL",
                pg.getHost(), pg.getMappedPort(5432), "appdb", "SET_ROLE", "static");
        RepositorioDescriptor repo = (e, r) -> Optional.of(d);
        ProveedorCredencial prov = x ->
                new CredencialEfimera("postgres", "postgres".toCharArray(), "", Instant.now().plusSeconds(3600));
        FuenteDatosMultiTenantHikari fuente =
                new FuenteDatosMultiTenantHikari(repo, prov, new PropagadorIdentidadPostgres(), 5);

        PublicadorAuditoriaEnMemoria pub = new PublicadorAuditoriaEnMemoria();
        ProcesoAuditoria auditoria = new ProcesoAuditoria(pub, K_AUDIT);
        RepositorioPoliticaEnMemoria politica = new RepositorioPoliticaEnMemoria().define("empresa-a", "lectura", "SELECT");

        ClienteGo cliente = ClienteGo.builder()
                .concesiones(concesiones)
                .fuente(fuente)
                .auditoria(auditoria)
                .autorizador(new AutorizarOperacion(politica, auditoria))
                .revocador(new RevocarAcceso(revocaciones))
                .construir();
        return new Cableado(cliente, fuente, pub);
    }

    private static String escalar(Connection cx, String sql) throws SQLException {
        try (var st = cx.prepareStatement(sql); var rs = st.executeQuery()) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    @Test
    void abrir_sesion_entrega_conexion_real_con_identidad_sin_secretos() throws Exception {
        Cableado w = cablear();
        try (FuenteDatosMultiTenantHikari fuente = w.fuente()) {
            try (SesionGo s = w.cliente().abrirSesion("empresa-a", "lectura", "ana@empresa-a", Duration.ofMinutes(15))) {
                assertEquals("1", escalar(s.conexion(), "SELECT 1"));
                assertEquals("ana@empresa-a",
                        escalar(s.conexion(), "SELECT current_setting('go.usuario_final', true)"));
                assertTrue(s.permite("SELECT"));
                assertFalse(s.permite("DROP"));
            }
            List<com.jofrantoba.go.contracts.dto.EventoAuditoria> ev = w.pub().eventos();
            assertEquals("ABRIR_SESION", ev.get(0).accion());
            assertEquals("CERRAR_SESION", ev.get(ev.size() - 1).accion());
            assertTrue(ProcesoAuditoria.verificarCadena(K_AUDIT, ev));
        }
    }

    @Test
    void revocar_corta_la_resolucion_aunque_la_concesion_siga_vigente() {
        Cableado w = cablear();
        try (FuenteDatosMultiTenantHikari fuente = w.fuente()) {
            String token;
            try (SesionGo s = w.cliente().abrirSesion("empresa-a", "lectura", "ana@empresa-a", Duration.ofMinutes(30))) {
                token = s.token();
                assertTrue(w.cliente().resolver(token).isPresent());
            }
            w.cliente().revocarUsuario("empresa-a", "ana@empresa-a");
            assertTrue(w.cliente().resolver(token).isEmpty());
        }
    }
}
