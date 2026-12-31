package com.jofrantoba.go.sdk;

import com.jofrantoba.go.adaptador.cupo.CupoAgotadoException;
import com.jofrantoba.go.adaptador.jdbc.FuenteDatosMultiTenantHikari;
import com.jofrantoba.go.adaptador.observabilidad.PropagadorIdentidadConTelemetria;
import com.jofrantoba.go.adaptador.observabilidad.ProveedorCredencialConTelemetria;
import com.jofrantoba.go.adaptador.observabilidad.PublicadorTelemetriaOtel;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.dto.EventoTelemetria;
import com.jofrantoba.go.contracts.dto.Operacion;
import com.jofrantoba.go.contracts.dto.Resultado;
import com.jofrantoba.go.contracts.puerto.FuenteDatosMultiTenant;
import com.jofrantoba.go.contracts.puerto.PublicadorTelemetria;
import com.jofrantoba.go.contracts.puerto.RepositorioDescriptor;
import com.jofrantoba.go.cp.adaptador.ListaRevocacionEnMemoria;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadMultimotor;
import com.jofrantoba.go.cp.adaptador.RegistroConcesionCifradoEnMemoria;
import com.jofrantoba.go.cp.proceso.ProcesoConcesion;
import com.jofrantoba.go.cp.proceso.RevocarAcceso;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.exporter.otlp.http.logs.OtlpHttpLogRecordExporter;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.export.BatchLogRecordProcessor;
import io.opentelemetry.sdk.resources.Resource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.lifecycle.Startables;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Recorrido completo: el SDK trabaja con PostgreSQL y su telemetría llega por OTLP con TLS 1.3 a un Collector
 * real con {@code go-observabilidad/collector/collector.yaml}. Paridad con TelemetriaE2E de .NET.
 */
class TelemetriaE2ETest {

    private static final String CLAVE = "hunter2-NO-DEBE-APARECER";
    private static final String USUARIO = "ana@empresa-a";
    private static final char[] PASE = "solo-laboratorio".toCharArray();
    private static final byte[] K = "clave-lab-de-32-bytes-xxxxxxxxxx".getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path dir;
    private KeyStore servidor;
    private GenericContainer<?> pg;
    private GenericContainer<?> collector;

    @BeforeEach
    void arrancar() throws Exception {
        servidor = certificado("servidor");
        pg = new GenericContainer<>("postgres:16-alpine").withEnv("POSTGRES_PASSWORD", CLAVE).withExposedPorts(5432)
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));
        collector = new GenericContainer<>("otel/opentelemetry-collector-contrib:0.140.0").withExposedPorts(4318)
                .withCopyToContainer(Transferable.of(Files.readAllBytes(
                        Path.of("../../go-observabilidad/collector/collector.yaml"))), "/etc/go/collector.yaml")
                .withCopyToContainer(Transferable.of(pem("CERTIFICATE", servidor.getCertificate("lab").getEncoded())), "/certs/server.crt")
                .withCopyToContainer(Transferable.of(pem("PRIVATE KEY", servidor.getKey("lab", PASE).getEncoded())), "/certs/server.key")
                .withCommand("--config=/etc/go/collector.yaml")
                .waitingFor(Wait.forLogMessage(".*Everything is ready.*", 1));
        Startables.deepStart(pg, collector).join();
    }

    @AfterEach
    void parar() {
        collector.stop();
        pg.stop();
    }

    private KeyStore certificado(String nombre) throws Exception {
        Path p12 = dir.resolve(nombre + ".p12");
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "lab", "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=localhost",
                "-ext", "san=dns:localhost", "-storetype", "PKCS12", "-keystore", p12.toString(),
                "-storepass", new String(PASE)).redirectErrorStream(true).start();
        String salida = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor() == 0, salida);
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(p12)) {
            ks.load(in, PASE);
        }
        return ks;
    }

    private static byte[] pem(String tipo, byte[] der) {
        return ("-----BEGIN " + tipo + "-----\n" + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(der)
                + "\n-----END " + tipo + "-----\n").getBytes(StandardCharsets.US_ASCII);
    }

    /** El exportador comprueba el certificado del Collector contra la CA dada. */
    private SdkLoggerProvider registros(KeyStore ca, String tls) throws Exception {
        KeyStore confianza = KeyStore.getInstance("PKCS12");
        confianza.load(null, null);
        confianza.setCertificateEntry("ca", ca.getCertificate("lab"));
        var tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(confianza);
        SSLContext ctx = SSLContext.getInstance(tls);
        ctx.init(null, tmf.getTrustManagers(), null);
        return SdkLoggerProvider.builder()
                .setResource(Resource.create(Attributes.of(AttributeKey.stringKey("service.name"), "go-sdk")))
                .addLogRecordProcessor(BatchLogRecordProcessor.builder(OtlpHttpLogRecordExporter.builder()
                        .setEndpoint("https://localhost:" + collector.getMappedPort(4318) + "/v1/logs")
                        .setTimeout(Duration.ofSeconds(3))
                        .setSslContext(ctx, (X509TrustManager) tmf.getTrustManagers()[0]).build()).build())
                .build();
    }

    private static void enviarPendiente(SdkLoggerProvider r) {
        r.shutdown().join(20, TimeUnit.SECONDS);
    }

    private FuenteDatosMultiTenantHikari pool(PublicadorTelemetria telemetria) {
        Descriptor d = new Descriptor("d1", "empresa-a", "lectura", "POSTGRESQL", pg.getHost(), pg.getMappedPort(5432),
                "postgres", "SET_ROLE", "static", "ventas");
        RepositorioDescriptor repo = new RepositorioDescriptor() {
            @Override
            public Optional<Descriptor> buscar(String empresa, String rol) {
                return Optional.empty();
            }

            @Override
            public Optional<Descriptor> buscar(String empresa, String fuente, String rol) {
                return fuente.equals("ventas") ? Optional.of(d) : Optional.empty();
            }
        };
        return new FuenteDatosMultiTenantHikari(repo, new ProveedorCredencialConTelemetria(
                x -> new CredencialEfimera("postgres", CLAVE.toCharArray(), "", Instant.now().plusSeconds(3600)), telemetria),
                new PropagadorIdentidadConTelemetria(new PropagadorIdentidadMultimotor(), telemetria), 5);
    }

    private static ClienteGo cliente(FuenteDatosMultiTenant fuente, PublicadorTelemetria telemetria) {
        var revocaciones = new ListaRevocacionEnMemoria();
        return ClienteGo.builder()
                .concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K), revocaciones))
                .fuente(fuente).revocador(new RevocarAcceso(revocaciones)).telemetria(telemetria).construir();
    }

    private static SesionGo abrir(ClienteGo go, String fuente) {
        return go.abrirSesion("empresa-a", fuente, "lectura", USUARIO, Duration.ofMinutes(5));
    }

    @Test
    void lo_que_hace_el_sdk_llega_al_collector_sin_secretos() throws Exception {
        SdkLoggerProvider registros = registros(servidor, "TLSv1.3");
        var telemetria = new PublicadorTelemetriaOtel(registros.get("go"));
        try (var pool = pool(telemetria)) {
            var pedidos = new AtomicInteger();
            ClienteGo go = cliente(c -> { // deja abrir una sola conexión de ventas
                if (c.fuente().equals("ventas") && pedidos.incrementAndGet() > 1) {
                    throw new CupoAgotadoException(c.empresa(), null);
                }
                return pool.getConnection(c);
            }, telemetria);
            String token;
            try (SesionGo s = abrir(go, "ventas")) {
                token = s.token();
                assertThrows(CupoAgotadoException.class, () -> abrir(go, "ventas"));
            }
            assertThrows(RuntimeException.class, () -> abrir(go, "rrhh")); // sin definir
            go.revocarUsuario("empresa-a", USUARIO);
            assertTrue(go.resolver(token).isEmpty());
        }
        // Alguien se equivoca y registra un secreto por el mismo canal: lo frena el Collector.
        registros.get("app").logRecordBuilder().setBody("conectando con password=" + CLAVE)
                .setAttribute(AttributeKey.stringKey("db.password"), CLAVE).emit();
        enviarPendiente(registros);

        String todo = collector.getLogs();
        for (String esperado : List.of("go.resolver_concesion ok", "go.emitir_credencial ok", "go.propagar_identidad ok",
                "go.abrir_pool ok", "go.cupo denegado", "go.abrir_pool fail_closed", "go.revocar ok",
                "go.resolver_concesion denegado", "conectando con", "go.rol: Str(ventas:lectura)",
                "go.motor: Str(POSTGRESQL)", "service.name: Str(go-sdk)")) {
            assertTrue(todo.contains(esperado), "no llegó: " + esperado);
        }
        for (String prohibido : List.of(CLAVE, "db.password", USUARIO)) {
            assertFalse(todo.contains(prohibido), "llegó: " + prohibido);
        }
    }

    @Test
    void el_collector_rechaza_tls_1_2_y_el_sdk_una_ca_ajena() throws Exception {
        marcar("marca-tls12", registros(servidor, "TLSv1.2"));
        marcar("marca-ajena", registros(certificado("ajena"), "TLSv1.3"));
        marcar("marca-buena", registros(servidor, "TLSv1.3"));
        String todo = collector.getLogs();
        assertTrue(todo.contains("marca-buena"));
        assertFalse(todo.contains("marca-tls12"));
        assertFalse(todo.contains("marca-ajena"));
    }

    private static void marcar(String marca, SdkLoggerProvider r) {
        new PublicadorTelemetriaOtel(r.get("go")).publicar(
                new EventoTelemetria(marca, null, Operacion.REVOCAR, Resultado.OK, null, 1));
        enviarPendiente(r);
    }

    @Test
    void con_el_collector_caido_las_sesiones_siguen_igual_de_rapido() throws Exception {
        SdkLoggerProvider registros = registros(servidor, "TLSv1.3");
        var telemetria = new PublicadorTelemetriaOtel(registros.get("go"));
        try (var pool = pool(telemetria)) {
            ClienteGo go = cliente(pool, telemetria);
            abrir(go, "ventas").close();
            collector.getDockerClient().stopContainerCmd(collector.getContainerId()).withTimeout(5).exec();
            long peor = 0;
            int n = 0;
            long fin = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            for (; System.nanoTime() < fin; n++) {
                long t = System.nanoTime();
                abrir(go, "ventas").close();
                peor = Math.max(peor, System.nanoTime() - t);
            }
            System.out.printf("[GO-TELEMETRIA] collector caído: %d sesiones, peor %.1f ms%n", n, peor / 1e6);
            assertTrue(n > 100, "sesiones: " + n);
            assertTrue(peor < 1_000_000_000L, "peor apertura: " + peor / 1_000_000 + " ms");
        } finally {
            enviarPendiente(registros);
        }
    }
}
