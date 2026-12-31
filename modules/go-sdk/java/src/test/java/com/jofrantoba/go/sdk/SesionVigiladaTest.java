package com.jofrantoba.go.sdk;

import com.jofrantoba.go.adaptador.jdbc.FuenteDatosMultiTenantHikari;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.cp.adaptador.ListaRevocacionEnMemoria;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
import com.jofrantoba.go.cp.adaptador.PublicadorAuditoriaEnMemoria;
import com.jofrantoba.go.cp.adaptador.RegistroConcesionCifradoEnMemoria;
import com.jofrantoba.go.cp.adaptador.RepositorioPoliticaEnMemoria;
import com.jofrantoba.go.cp.proceso.AccesoDenegadoException;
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

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Auditoría P0-03: revocar o vencer también vale para las sesiones ya abiertas. Paridad con SesionVigiladaE2E de .NET. */
class SesionVigiladaTest {

    private static final byte[] K = "clave-lab-32-bytes-xxxxxxxxxxxxx".getBytes(StandardCharsets.UTF_8);
    private static GenericContainer<?> pg;
    private static Connection admin;

    private final PublicadorAuditoriaEnMemoria eventos = new PublicadorAuditoriaEnMemoria();
    private final FuenteDatosMultiTenantHikari fuente = new FuenteDatosMultiTenantHikari(
            (e, r) -> Optional.of(new Descriptor("d", e, r, "POSTGRESQL", "127.0.0.1", pg.getMappedPort(5432), "postgres", "SET_ROLE", "x")),
            d -> new CredencialEfimera("app", "app".toCharArray(), "", Instant.now().plusSeconds(3600)),
            new PropagadorIdentidadPostgres(), 2);

    @BeforeAll
    static void arriba() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        pg = new GenericContainer<>("postgres:16-alpine").withEnv("POSTGRES_PASSWORD", "postgres").withExposedPorts(5432)
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));
        pg.start();
        admin = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + pg.getMappedPort(5432) + "/postgres", "postgres", "postgres");
        try (var s = admin.createStatement()) {
            s.execute("create role app login password 'app'; create table pago (importe int); grant all on pago to app");
        }
    }

    @AfterAll
    static void abajo() throws Exception {
        if (admin != null) admin.close();
        if (pg != null) pg.stop();
    }

    private ClienteGo cliente() {
        var revocaciones = new ListaRevocacionEnMemoria();
        var politica = new RepositorioPoliticaEnMemoria().define("empresa-a", "caja", "PAGAR");
        return ClienteGo.builder().concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K), revocaciones))
                .fuente(fuente).auditoria(new ProcesoAuditoria(eventos, K)).autorizador(new AutorizarOperacion(politica))
                .revocador(new RevocarAcceso(revocaciones))
                .vigilarSesiones(Duration.ofMillis(200))
                .construir();
    }

    private static int numero(Connection c, String sql) throws SQLException {
        try (var s = c.createStatement(); var r = s.executeQuery(sql)) {
            r.next();
            return r.getInt(1);
        }
    }

    private static int enLaBd() throws SQLException {
        return numero(admin, "select count(*) from pg_stat_activity where usename = 'app'");
    }

    private void comprobarCortada(SesionGo s, String motivo) throws Exception {
        String r;
        try {
            r = "sigue funcionando: " + numero(s.conexion(), "select 1");
        } catch (SQLException e) {
            r = "ya no funciona";
        }
        System.out.println("[GO-SESION] sesión " + motivo + ": " + r);
        assertEquals("ya no funciona", r);
        assertFalse(s.permite("PAGAR"));
        assertThrows(AccesoDenegadoException.class, () -> s.exigir("PAGAR"));
        assertTrue(eventos.eventos().stream().anyMatch(e -> e.accion().equals("SESION_CORTADA:" + motivo)));
        s.close(); // cerrarla después no falla ni la devuelve al pool
    }

    @Test
    void revocar_corta_la_sesion_abierta_y_solo_esa() throws Exception {
        ClienteGo go = cliente();
        try (fuente; go; SesionGo luis = go.abrirSesion("empresa-a", "caja", "luis", Duration.ofMinutes(10))) {
            SesionGo ana = go.abrirSesion("empresa-a", "caja", "ana", Duration.ofMinutes(10));
            assertTrue(ana.permite("PAGAR"));
            ana.conexion().setAutoCommit(false);
            try (var st = ana.conexion().createStatement()) {
                st.executeUpdate("insert into pago values (1)");
            }
            go.revocarUsuario("empresa-a", "ana");
            Thread.sleep(1000);
            comprobarCortada(ana, "revocada");
            assertEquals(1, numero(luis.conexion(), "select 1"));
            assertEquals(0, numero(admin, "select count(*) from pago"), "lo que no confirmó se deshace");
            assertEquals(1, enLaBd(), "la sesión de ana ya no está en la BD");
            try (SesionGo otra = go.abrirSesion("empresa-a", "caja", "eva", Duration.ofMinutes(10))) {
                assertEquals(1, numero(otra.conexion(), "select 1"), "el pool sigue sano");
            }
        }
    }

    @Test
    void una_sesion_no_dura_mas_que_su_concesion() throws Exception {
        ClienteGo go = cliente();
        try (fuente; go) {
            SesionGo s = go.abrirSesion("empresa-a", "caja", "ana", Duration.ofSeconds(1));
            assertEquals(1, numero(s.conexion(), "select 1"));
            Thread.sleep(1800);
            comprobarCortada(s, "vencida");
        }
    }
}
