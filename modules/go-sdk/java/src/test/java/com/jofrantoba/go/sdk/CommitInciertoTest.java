package com.jofrantoba.go.sdk;

import com.jofrantoba.go.adaptador.jdbc.FuenteDatosMultiTenantHikari;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.FuenteDatosMultiTenant;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
import com.jofrantoba.go.cp.adaptador.RegistroConcesionCifradoEnMemoria;
import com.jofrantoba.go.cp.proceso.ProcesoAuditoria;
import com.jofrantoba.go.cp.proceso.ProcesoConcesion;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Auditoría P0-05 y P1-03: una transacción que quizá ya se confirmó no se repite. Paridad con CommitIncierto de .NET. */
class CommitInciertoTest {

    private static final byte[] K = "clave-lab-32-bytes-xxxxxxxxxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final PoliticaReintento RAPIDA = PoliticaReintento.builder().retardoBase(Duration.ofMillis(1)).build();

    /** Conexión falsa: anota lo que se le pide y falla donde se le indique. */
    private static final class Falsa implements FuenteDatosMultiTenant {
        final List<String> pedido = Collections.synchronizedList(new ArrayList<>());
        final Map<String, SQLException> fallos;

        Falsa(Map<String, SQLException> fallos) {
            this.fallos = fallos;
        }

        @Override
        public Connection getConnection(com.jofrantoba.go.contracts.dto.Concesion c) {
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class[]{Connection.class}, (p, m, a) -> {
                String que = m.getName().equals("setAutoCommit") ? "setAutoCommit:" + a[0] : m.getName();
                pedido.add(que);
                if (fallos.containsKey(que)) {
                    throw fallos.get(que);
                }
                return m.getReturnType() == boolean.class ? (Object) m.getName().equals("getAutoCommit") : null;
            });
        }
    }

    private static ClienteGo.Builder cliente(FuenteDatosMultiTenant f) {
        return ClienteGo.builder().concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K))).fuente(f);
    }

    private static <T> T transaccion(ClienteGo go, TrabajoTx<T> trabajo) {
        return go.enTransaccion("empresa-a", "escritura", "ana", Duration.ofMinutes(5), trabajo, RAPIDA);
    }

    @Test
    void commit_sin_respuesta_no_se_repite() {
        var f = new Falsa(Map.of("commit", new SQLException("se cortó", "08006")));
        int[] veces = {0};
        assertThrows(ResultadoInciertoException.class, () -> transaccion(cliente(f).construir(), (s, cx) -> ++veces[0]));
        assertEquals(1, veces[0]);
    }

    @Test
    void commit_rechazado_por_la_bd_si_se_repite() {
        var f = new Falsa(Map.of("commit", new SQLException("serialización", "40001")));
        int[] veces = {0};
        assertThrows(ReintentosAgotadosException.class, () -> transaccion(cliente(f).construir(), (s, cx) -> ++veces[0]));
        assertEquals(4, veces[0]);
    }

    @Test
    void commit_rechazado_por_una_restriccion_se_informa_tal_cual() {
        var f = new Falsa(Map.of("commit", new SQLException("diferida", "23503")));
        var e = assertThrows(ClienteGoException.class, () -> transaccion(cliente(f).construir(), (s, cx) -> 1));
        assertEquals("23503", ((SQLException) e.getCause()).getSQLState());
    }

    @Test
    void si_falla_el_cierre_tras_confirmar_se_devuelve_el_resultado() {
        var f = new Falsa(Map.of("close", new SQLException("se cortó", "08006")));
        int[] veces = {0};
        int r = transaccion(cliente(f).construir(), (s, cx) -> ++veces[0]);
        assertEquals(1, r);
    }

    @Test
    void si_falla_el_rollback_no_se_toca_autocommit_y_la_conexion_se_descarta() {
        var f = new Falsa(Map.of("rollback", new SQLException("no se pudo", "XX000")));
        assertThrows(ClienteGoException.class, () -> transaccion(cliente(f).construir(), (s, cx) -> {
            throw new SQLException("falla", "42601");
        }));
        assertFalse(f.pedido.contains("setAutoCommit:true"), "en JDBC eso confirmaría el trabajo a medias");
        assertTrue(f.pedido.contains("abort"), "" + f.pedido);
    }

    @Test
    void si_no_se_puede_auditar_la_apertura_la_conexion_se_devuelve() {
        var f = new Falsa(Map.of());
        var auditoria = new ProcesoAuditoria(e -> { throw new IllegalStateException("auditoría caída"); }, K);
        assertThrows(IllegalStateException.class, () -> cliente(f).auditoria(auditoria).construir()
                .abrirSesion("empresa-a", "lectura", "ana", Duration.ofMinutes(5)));
        assertTrue(f.pedido.contains("close"), "" + f.pedido);
    }

    /** Entre la aplicación y PostgreSQL: deja pasar el primer COMMIT, se queda con la respuesta y corta. */
    private static final class CortaTrasCommit implements AutoCloseable {
        final ServerSocket entrada = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        final AtomicBoolean cortado = new AtomicBoolean();
        private final int destino;

        CortaTrasCommit(int destino) throws IOException {
            this.destino = destino;
            Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        atender(entrada.accept());
                    }
                } catch (IOException e) {
                    // se cerró
                }
            });
        }

        private void atender(Socket app) throws IOException {
            Socket bd = new Socket("127.0.0.1", destino);
            AtomicBoolean callar = new AtomicBoolean();
            Thread.ofVirtual().start(() -> copiar(app, bd, callar, true));
            Thread.ofVirtual().start(() -> copiar(bd, app, callar, false));
        }

        private void copiar(Socket de, Socket a, AtomicBoolean callar, boolean ida) {
            byte[] b = new byte[8192];
            try (de; a) {
                InputStream in = de.getInputStream();
                OutputStream out = a.getOutputStream();
                for (int n; (n = in.read(b)) > 0; ) {
                    if (ida && new String(b, 0, n, StandardCharsets.ISO_8859_1).contains("COMMIT\0")
                            && cortado.compareAndSet(false, true)) {
                        callar.set(true);
                    }
                    if (!ida && callar.get()) {
                        return; // la BD ya respondió: confirmó
                    }
                    out.write(b, 0, n);
                }
            } catch (IOException e) {
                // cortado
            }
        }

        @Override
        public void close() throws IOException {
            entrada.close();
        }
    }

    @Test
    void postgresql_confirma_y_se_pierde_la_respuesta() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        try (var pg = new GenericContainer<>("postgres:16-alpine").withEnv("POSTGRES_PASSWORD", "postgres").withExposedPorts(5432)
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2))) {
            pg.start();
            try (Connection admin = DriverManager.getConnection(
                    "jdbc:postgresql://127.0.0.1:" + pg.getMappedPort(5432) + "/postgres", "postgres", "postgres");
                 Statement st = admin.createStatement(); var red = new CortaTrasCommit(pg.getMappedPort(5432))) {
                st.execute("create table pago (importe int)");
                var d = new Descriptor("d", "empresa-a", "escritura", "POSTGRESQL", "127.0.0.1", red.entrada.getLocalPort(),
                        "postgres", "SET_ROLE", "x");
                try (var f = new FuenteDatosMultiTenantHikari((e, r) -> Optional.of(d),
                        x -> new CredencialEfimera("postgres", "postgres".toCharArray(), "", Instant.now().plusSeconds(3600)),
                        new PropagadorIdentidadPostgres(), 2)) {
                    ClienteGo go = cliente(f).construir();
                    TrabajoTx<Integer> pagar = (s, cx) -> {
                        try (Statement p = cx.createStatement()) {
                            return p.executeUpdate("insert into pago values (100)");
                        }
                    };
                    RuntimeException e = null;
                    try {
                        transaccion(go, pagar);
                    } catch (RuntimeException x) {
                        e = x;
                    }
                    assertTrue(red.cortado.get());
                    int pagos;
                    try (var r = st.executeQuery("select count(*) from pago")) {
                        r.next();
                        pagos = r.getInt(1);
                    }
                    System.out.println("[GO-COMMIT] pagos registrados: " + pagos + ", la aplicación recibió: " + e);
                    assertEquals(1, pagos, "el pago se aplicó dos veces");
                    assertEquals(ResultadoInciertoException.class, e.getClass());
                    transaccion(go, pagar); // el pool sigue sirviendo
                }
            }
        }
    }
}
