package com.jofrantoba.go.gobierno;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jofrantoba.go.adaptador.definicion.RepositorioDefinicionPoolJdbc;
import com.jofrantoba.go.adaptador.gobierno.ClienteGobiernoHttp;
import com.jofrantoba.go.adaptador.gobierno.ClienteGobiernoHttp.CredencialNegadaException;
import com.jofrantoba.go.adaptador.gobierno.MaterialMtls;
import com.jofrantoba.go.adaptador.jdbc.FuenteDatosMultiTenantHikari;
import com.jofrantoba.go.adaptador.openbao.ProveedorCredencialOpenBao;
import com.jofrantoba.go.adaptador.openbao.ProveedorCredencialOpenBao.CredencialOpenBaoException;
import com.jofrantoba.go.adaptador.openbao.RevocadorCredencialOpenBao;
import com.jofrantoba.go.adaptador.openbao.SesionOpenBao;
import com.jofrantoba.go.adaptador.rotacion.OpcionesRotacion;
import com.jofrantoba.go.adaptador.transporte.BordeOpenBao;
import com.jofrantoba.go.adaptador.transporte.ModoTransporte;
import com.jofrantoba.go.contracts.dto.AmbitoAcceso;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.cp.adaptador.RegistroGeneracionEnMemoria;
import com.jofrantoba.go.cp.adaptador.ListaRevocacionEnMemoria;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
import com.jofrantoba.go.cp.adaptador.RegistroConcesionCifradoEnMemoria;
import com.jofrantoba.go.cp.proceso.AccesoDenegadoException;
import com.jofrantoba.go.cp.proceso.ProcesoConcesion;
import com.jofrantoba.go.gobierno.control.ServidorGobierno;
import com.jofrantoba.go.gobierno.proceso.ProcesoAutorizar;
import com.jofrantoba.go.gobierno.proceso.ProcesoConcesiones;
import com.jofrantoba.go.gobierno.proceso.ProcesoConcesiones.Decision;
import com.jofrantoba.go.gobierno.proceso.ProcesoCredenciales;
import com.jofrantoba.go.gobierno.proceso.ProcesoDefiniciones;
import com.jofrantoba.go.gobierno.repositorio.Bd;
import com.jofrantoba.go.sdk.ClienteGo;
import com.jofrantoba.go.sdk.SesionGo;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cadena completa con OpenBao real: raíz → intermedia → certificado → go-gobierno y OpenBao → usuario de BD propio → sesión.
 * Se configura con el mismo {@code openbao/pki.sh} que se entrega. Paridad con la prueba de OpenBao en GobiernoE2E (.NET).
 */
class OpenBaoPkiE2ETest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final byte[] K = "clave-lab-32-bytes-xxxxxxxxxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final Duration ESPERA = Duration.ofSeconds(5);
    private static final String ANA = "ana|norte|operaciones:read-write,reportes:read-only";
    private static final String PAGOS = "spiffe://prod.supergoadmin.io/tiendapay/pagos-api";
    private static final String REPORTES = "spiffe://prod.supergoadmin.io/tiendapay/reportes-api";

    @TempDir
    static Path dir;
    private static final Network RED = Network.newNetwork();
    private static Lab lab;
    private static GenericContainer<?> bao;
    private static HttpClient http;
    private static ServidorGobierno servicio;
    private static Bd bd;
    private static ProcesoDefiniciones yaml;
    private static ProcesoConcesiones concesiones;
    private static MaterialMtls servidor;

    @BeforeAll
    static void arriba() throws Exception {
        lab = new Lab();
        try (Connection c = lab.admin("postgres"); var s = c.createStatement()) {
            s.execute("CREATE DATABASE operaciones");
            s.execute("CREATE DATABASE reportes");
        }
        bao = new GenericContainer<>("openbao/openbao:2.2.0").withNetwork(RED).withNetworkAliases("openbao")
                .withEnv("BAO_DEV_ROOT_TOKEN_ID", "root")
                .withCreateContainerCmdModifier(c -> c.withHostName("openbao")) // el certificado de -dev-tls incluye el nombre del equipo
                .withCommand("server", "-dev", "-dev-tls", "-dev-listen-address=0.0.0.0:8200")
                .withExtraHost("host.docker.internal", "host-gateway").withExposedPorts(8200)
                .withCopyFileToContainer(MountableFile.forHostPath(Path.of("../openbao/pki.sh").toAbsolutePath()), "/pki.sh")
                .waitingFor(Wait.forHttp("/v1/sys/health").forPort(8200).usingTls().allowInsecure().forStatusCode(200));
        bao.start();
        Files.writeString(dir.resolve("openbao-ca.pem"), sh("cat $BAO_CACERT"));
        http = HttpClient.newBuilder().sslContext(soloConfia("openbao-ca.pem")).build();

        sh("bao secrets enable database");
        sh("bao write database/config/pg plugin_name=postgresql-database-plugin allowed_roles='*' username=postgres password=postgres"
                + " connection_url='postgresql://{{username}}:{{password}}@host.docker.internal:" + lab.pg.getMappedPort(5432) + "/postgres?sslmode=disable'");
        for (String rol : List.of("norte-operaciones-rw", "norte-reportes-ro")) {
            rolBd(rol, "10m");
        }
        sh("sh /pki.sh laboratorio prod && sh /pki.sh gobierno prod localhost norte-operaciones-rw norte-reportes-ro");
        sh("sh /pki.sh componente prod tiendapay pagos-api norte-operaciones-rw");
        sh("sh /pki.sh componente prod tiendapay reportes-api norte-reportes-ro");
        Files.writeString(dir.resolve("raiz.pem"), sh("bao read -field=certificate pki_raiz/cert/ca"));
        Files.writeString(dir.resolve("prod.pem"), sh("bao read -field=certificate pki_prod/cert/ca"));

        bd = lab.gobierno("gobierno");
        yaml = new ProcesoDefiniciones(bd);
        concesiones = new ProcesoConcesiones(bd);
        yaml.importar(Lab.ADMIN, lab.local(Lab.ejemplo()), false);
        yaml.importar(Lab.ADMIN, lab.local(Files.readString(Path.of("../ejemplos/reportes.yaml"))), false);
        concesiones.aprobarPolitica(Lab.APROBADOR, "operaciones", "read-write", 1, "revisada");
        concesiones.aprobarPolitica(Lab.APROBADOR, "reportes", "read-only", 1, "revisada");
        concesiones.decidir(Lab.APROBADOR, "grant-001", Decision.APPROVE, "necesaria");
        concesiones.decidir(Lab.APROBADOR, "grant-002", Decision.APPROVE, "necesaria");
        // Confía solo en la intermedia de su entorno: la de otro no puede fabricar identidades de este.
        servidor = guardar("servidor", pedir("root", "pki_prod/issue/go-gobierno",
                Map.of("common_name", "localhost", "uri_sans", "spiffe://prod.supergoadmin.io/go/gobierno", "private_key_format", "pkcs8")).path("data"), "prod.pem");
        servicio = new ServidorGobierno(new ProcesoAutorizar(bd, Duration.ofSeconds(3)), concesiones, yaml, null, GobiernoE2ETest.IDP, servidor, 0, 0);
        servicio.iniciar();
    }

    @AfterAll
    static void abajo() {
        servicio.close();
        bao.stop();
        lab.close();
        RED.close();
    }

    // ---------- Laboratorio ----------

    private static String sh(String orden) throws Exception {
        var r = bao.execInContainer("sh", "-c", "export BAO_ADDR=https://127.0.0.1:8200 BAO_TOKEN=root BAO_CACERT=$(find /tmp -name '*-ca.pem' | head -1); " + orden);
        assertEquals(0, r.getExitCode(), orden + "\n" + r.getStdout() + r.getStderr());
        return r.getStdout();
    }

    private static void rolBd(String rol, String vida) throws Exception {
        sh("bao write database/roles/" + rol + " db_name=pg default_ttl=" + vida + " max_ttl=" + vida
                + " creation_statements=\"CREATE ROLE \\\"{{name}}\\\" LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}' CONNECTION LIMIT 1\""
                + " revocation_statements=\"ALTER ROLE \\\"{{name}}\\\" NOLOGIN; SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = '{{name}}'; DROP ROLE IF EXISTS \\\"{{name}}\\\"\"");
    }

    private static javax.net.ssl.SSLContext soloConfia(String pem) throws Exception {
        var ks = java.security.KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setCertificateEntry("ca", certificado(dir.resolve(pem)));
        var f = javax.net.ssl.TrustManagerFactory.getInstance("PKIX");
        f.init(ks);
        var c = javax.net.ssl.SSLContext.getInstance("TLS");
        c.init(null, f.getTrustManagers(), null);
        return c;
    }

    private static X509Certificate certificado(Path p) throws Exception {
        try (var in = Files.newInputStream(p)) {
            return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
    }

    private static String url() {
        return "https://localhost:" + bao.getMappedPort(8200);
    }

    private static HttpResponse<String> enviar(String token, String ruta, Map<String, String> datos) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url() + "/v1/" + ruta)).header("X-Vault-Token", token)
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(datos))).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode pedir(String token, String ruta, Map<String, String> datos) throws Exception {
        HttpResponse<String> r = enviar(token, ruta, datos);
        assertEquals(200, r.statusCode(), ruta + " " + r.body());
        return JSON.readTree(r.body());
    }

    private static MaterialMtls guardar(String nombre, JsonNode datos, String confianza) throws Exception {
        Files.writeString(dir.resolve(nombre + ".key"), datos.path("private_key").asText() + "\n");
        Files.writeString(dir.resolve(nombre + ".crt"), datos.path("certificate").asText() + "\n" + datos.path("issuing_ca").asText() + "\n");
        return new MaterialMtls(dir.resolve(nombre + ".crt"), dir.resolve(nombre + ".key"), dir.resolve(confianza));
    }

    /** El mismo certificado, confiando en la CA del servidor OpenBao. */
    private static MaterialMtls paraOpenBao(String nombre) {
        return new MaterialMtls(dir.resolve(nombre + ".crt"), dir.resolve(nombre + ".key"), dir.resolve("openbao-ca.pem"));
    }

    private static Map<String, String> secreto(String componente) throws Exception {
        return sh("sh /pki.sh primer-secreto prod tiendapay " + componente).lines().map(l -> l.split("=", 2))
                .collect(Collectors.toMap(p -> p[0], p -> p[1]));
    }

    /** Lo que hace el despliegue: cambia el secreto de un solo uso por el primer certificado. */
    private static MaterialMtls primerCertificado(String componente, String id) throws Exception {
        String token = pedir("", "auth/approle/login", secreto(componente)).path("auth").path("client_token").asText();
        return guardar(componente, pedir(token, "pki_prod/issue/prod.tiendapay." + componente,
                Map.of("common_name", "prod.tiendapay." + componente, "uri_sans", id, "exclude_cn_from_sans", "true", "private_key_format", "pkcs8")).path("data"), "raiz.pem");
    }

    private static SesionOpenBao sesion(MaterialMtls m, String rol) {
        return new SesionOpenBao(URI.create(url()), m, rol, ESPERA);
    }

    private static Descriptor descriptor(String rolBd) {
        return new Descriptor("d", "norte", "x", "POSTGRESQL", "127.0.0.1", 1, "x", "SET_ROLE", "database/creds/" + rolBd);
    }

    private record Aplicacion(ClienteGo go, FuenteDatosMultiTenantHikari fuente) implements AutoCloseable {
        @Override
        public void close() {
            go.close();
            fuente.close();
        }
    }

    private static Aplicacion aplicacion(MaterialMtls gobierno, SesionOpenBao openbao) {
        PGSimpleDataSource central = new PGSimpleDataSource();
        central.setUrl(lab.url("gobierno"));
        central.setUser("postgres");
        central.setPassword("postgres");
        var fuente = new FuenteDatosMultiTenantHikari(new RepositorioDefinicionPoolJdbc(central), new ProveedorCredencialOpenBao(openbao),
                new PropagadorIdentidadPostgres(), 3);
        return new Aplicacion(ClienteGo.builder().fuente(fuente).verificador(GobiernoE2ETest.IDP)
                .concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K), new ListaRevocacionEnMemoria()))
                .gobierno(new ClienteGobiernoHttp(URI.create("https://localhost:" + servicio.puertoAplicaciones()), gobierno))
                .vigilarSesiones(Duration.ofMillis(200)).construir(), fuente);
    }

    private static String usuario(SesionGo s) throws Exception {
        return Lab.uno(s.conexion(), "select current_user || ' ' || current_database() || ' ' || current_setting('go.usuario_final')");
    }

    private static int estado(String token, String ruta, Map<String, String> datos) throws Exception {
        return enviar(token, ruta, datos).statusCode();
    }

    // ---------- Pruebas ----------

    @Test
    void de_la_raiz_a_la_sesion_y_nadie_obtiene_lo_ajeno() throws Exception {
        sh("sh /pki.sh componente prod tiendapay pagos-api norte-operaciones-rw");
        MaterialMtls pagos = primerCertificado("pagos-api", PAGOS);
        MaterialMtls reportes = primerCertificado("reportes-api", REPORTES);
        X509Certificate hoja = certificado(dir.resolve("pagos-api.crt"));
        X509Certificate intermedia = certificado(dir.resolve("prod.pem"));
        X509Certificate raiz = certificado(dir.resolve("raiz.pem"));
        hoja.verify(intermedia.getPublicKey());
        intermedia.verify(raiz.getPublicKey());
        assertEquals(PAGOS, hoja.getSubjectAlternativeNames().iterator().next().get(1));
        assertEquals(-1, hoja.getBasicConstraints(), "un certificado de aplicación no firma otros");
        assertEquals(0, intermedia.getBasicConstraints(), "la intermedia no crea más intermedias");

        try (Aplicacion a = aplicacion(pagos, sesion(paraOpenBao("pagos-api"), "prod.tiendapay.pagos-api"));
             SesionGo s = a.go.abrirSesionConToken(ANA, "operaciones", "read-write", Duration.ofMinutes(5))) {
            String u = usuario(s);
            System.out.println("[GO-PKI] sesión de pagos-api: " + u);
            assertTrue(u.startsWith("v-cert") && u.endsWith(" operaciones ana"), u);
        }

        // Certificados: cada quien pide solo el suyo.
        Map<String, String> usado = secreto("pagos-api");
        String alta = pedir("", "auth/approle/login", usado).path("auth").path("client_token").asText();
        var otra = enviar(alta, "pki_prod/issue/prod.tiendapay.pagos-api", Map.of("common_name", "prod.tiendapay.pagos-api", "uri_sans", REPORTES));
        assertEquals(400, otra.statusCode(), "identidad ajena");
        assertTrue(otra.body().contains("URI Subject"), otra.body());
        assertNotEquals(200, estado("", "auth/approle/login", usado), "el secreto sirve una vez");
        String altaReportes = pedir("", "auth/approle/login", secreto("reportes-api")).path("auth").path("client_token").asText();
        assertEquals(403, estado(altaReportes, "pki_prod/issue/prod.tiendapay.pagos-api", Map.of("common_name", "prod.tiendapay.pagos-api", "uri_sans", PAGOS)), "rol ajeno");

        // Credenciales: aunque evite a GO, reportes-api no llega a la base de pagos.
        var ajeno = assertThrows(CredencialOpenBaoException.class, () -> new ProveedorCredencialOpenBao(
                sesion(paraOpenBao("reportes-api"), "prod.tiendapay.pagos-api")).obtener(descriptor("norte-operaciones-rw")));
        System.out.println("[GO-PKI] reportes-api entra como pagos-api: " + ajeno.getMessage());
        var suyo = new ProveedorCredencialOpenBao(sesion(paraOpenBao("reportes-api"), "prod.tiendapay.reportes-api"));
        assertFalse(suyo.obtener(descriptor("norte-reportes-ro")).usuario().isBlank());
        var negado = assertThrows(CredencialOpenBaoException.class, () -> suyo.obtener(descriptor("norte-operaciones-rw")));
        System.out.println("[GO-PKI] reportes-api pide la credencial de pagos-api: " + negado.getMessage());
        try (Aplicacion a = aplicacion(reportes, sesion(paraOpenBao("reportes-api"), "prod.tiendapay.reportes-api"))) {
            assertThrows(AccesoDenegadoException.class, () -> a.go.abrirSesionConToken(ANA, "operaciones", "read-write", Duration.ofMinutes(5)));
            a.go.abrirSesionConToken(ANA, "reportes", "read-only", Duration.ofMinutes(5)).close();
        }
    }

    @Test
    void otro_entorno_no_puede_fabricar_identidades_de_produccion() throws Exception {
        sh("sh /pki.sh laboratorio qa");
        sh("bao write pki_qa/roles/abuso allow_any_name=true allowed_uri_sans='*' require_cn=false key_type=ec key_bits=256 ttl=1h");
        MaterialMtls falso = guardar("falso", pedir("root", "pki_qa/issue/abuso", Map.of("common_name", "prod.tiendapay.pagos-api", "uri_sans", PAGOS, "private_key_format", "pkcs8")).path("data"), "raiz.pem");
        certificado(dir.resolve("falso.crt")).checkValidity();
        var c = new ClienteGobiernoHttp(URI.create("https://localhost:" + servicio.puertoAplicaciones()), falso);
        assertThrows(IllegalStateException.class, () -> c.autorizar(List.of(new AmbitoAcceso("norte", "operaciones", "read-write", false))), "go-gobierno");
        assertThrows(CredencialOpenBaoException.class, () -> new ProveedorCredencialOpenBao(
                sesion(paraOpenBao("falso"), "prod.tiendapay.pagos-api")).obtener(descriptor("norte-operaciones-rw")), "OpenBao");
    }

    @Test
    void la_baja_borra_sus_usuarios_y_la_rotacion_revoca_los_suyos() throws Exception {
        sh("sh /pki.sh componente prod tiendapay temporal norte-operaciones-rw");
        primerCertificado("temporal", "spiffe://prod.supergoadmin.io/tiendapay/temporal");
        SesionOpenBao s = sesion(paraOpenBao("temporal"), "prod.tiendapay.temporal");
        var proveedor = new ProveedorCredencialOpenBao(s);
        CredencialEfimera a = proveedor.obtener(descriptor("norte-operaciones-rw"));
        CredencialEfimera b = proveedor.obtener(descriptor("norte-operaciones-rw"));
        new RevocadorCredencialOpenBao(s).revocar(a.leaseId());
        assertFalse(existe(a.usuario()), "revocado al rotar");
        assertTrue(existe(b.usuario()));

        // Un administrador anula el token: el SDK entra otra vez sin que la aplicación lo note.
        Thread.sleep(5100);
        sh("for i in $(bao list -format=json auth/token/accessors | tr -d '[]\", '); do bao token lookup -format=json -accessor $i 2>/dev/null"
                + " | grep -q tiendapay.temporal && bao token revoke -accessor $i; done; true");
        CredencialEfimera c = proveedor.obtener(descriptor("norte-operaciones-rw"));
        assertTrue(existe(c.usuario()));

        sh("sh /pki.sh baja prod tiendapay temporal");
        long t = System.nanoTime();
        while (existe(c.usuario()) && System.nanoTime() - t < 10_000_000_000L) {
            Thread.sleep(100);
        }
        System.out.printf("[GO-PKI] baja: usuario de BD borrado en %d ms%n", (System.nanoTime() - t) / 1_000_000);
        assertFalse(existe(c.usuario()));
        assertThrows(CredencialOpenBaoException.class, () -> proveedor.obtener(descriptor("norte-operaciones-rw")));
    }

    /** La aplicación no tiene permisos en OpenBao: las credenciales las entrega go-gobierno, contadas y mientras haya concesión. */
    @Test
    void go_gobierno_entrega_las_credenciales_y_las_retira_aunque_no_se_use_el_sdk() throws Exception {
        sh("sh /pki.sh componente prod tiendapay pagos-api"); // sin roles de BD
        MaterialMtls pagos = primerCertificado("pagos-api", PAGOS);
        MaterialMtls reportes = primerCertificado("reportes-api", REPORTES);
        assertThrows(CredencialOpenBaoException.class, () -> new ProveedorCredencialOpenBao(
                sesion(paraOpenBao("pagos-api"), "prod.tiendapay.pagos-api")).obtener(descriptor("norte-operaciones-rw")), "directo en OpenBao");

        SesionOpenBao propia = sesion(paraOpenBao("servidor"), "prod.go.gobierno");
        var entrega = new ProcesoCredenciales(bd, new ProveedorCredencialOpenBao(propia), new RevocadorCredencialOpenBao(propia));
        try (var s = new ServidorGobierno(new ProcesoAutorizar(bd, Duration.ofSeconds(3)), concesiones, yaml, entrega, GobiernoE2ETest.IDP, servidor, 0, 0)) {
            s.iniciar();
            URI base = URI.create("https://localhost:" + s.puertoAplicaciones());
            var cliente = new ClienteGobiernoHttp(base, pagos);
            var credenciales = cliente.credenciales();
            Descriptor d = new Descriptor("d", "norte", "read-write", "POSTGRESQL", "127.0.0.1", 1, "x", "SET_ROLE", "x", "operaciones");
            yaml.importar(Lab.ADMIN, lab.local(Lab.ejemplo()).replace("connectionLimit: 20", "connectionLimit: 3"), false);

            // Con el SDK, y al cerrar se devuelve.
            PGSimpleDataSource central = new PGSimpleDataSource();
            central.setUrl(lab.url("gobierno"));
            central.setUser("postgres");
            central.setPassword("postgres");
            try (var fuente = new FuenteDatosMultiTenantHikari(new RepositorioDefinicionPoolJdbc(central), credenciales, new PropagadorIdentidadPostgres(), 1,
                    ModoTransporte.PLANO, null, OpcionesRotacion.porDefecto(new RegistroGeneracionEnMemoria(), credenciales, "r1"), null);
                 ClienteGo go = ClienteGo.builder().fuente(fuente).verificador(GobiernoE2ETest.IDP).gobierno(cliente)
                         .concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K), new ListaRevocacionEnMemoria())).construir();
                 SesionGo x = go.abrirSesionConToken(ANA, "operaciones", "read-write", Duration.ofMinutes(5))) {
                System.out.println("[GO-ENTREGA] sesión: " + usuario(x));
                assertEquals("1", vivas());
            }
            assertEquals("0", vivas(), "al cerrar se devuelve");

            assertThrows(CredencialNegadaException.class, () -> new ClienteGobiernoHttp(base, reportes).credenciales().obtener(d), "sin concesión");

            // Sin el SDK: la aplicación usa la credencial por su cuenta.
            CredencialEfimera c = credenciales.obtener(d);
            try (Connection suelta = java.sql.DriverManager.getConnection(lab.url("operaciones"), c.usuario(), new String(c.secreto()))) {
                var doble = assertThrows(java.sql.SQLException.class, () -> java.sql.DriverManager.getConnection(lab.url("operaciones"), c.usuario(), new String(c.secreto())));
                System.out.println("[GO-ENTREGA] segunda conexión con la misma credencial: " + doble.getMessage());
                CredencialEfimera otra = credenciales.obtener(d);
                credenciales.obtener(d);
                var lleno = assertThrows(CredencialNegadaException.class, () -> credenciales.obtener(d));
                System.out.println("[GO-ENTREGA] cuarta credencial con límite 3: " + lleno.getMessage());
                new ClienteGobiernoHttp(base, reportes).credenciales().revocar(otra.leaseId());
                assertTrue(existe(otra.usuario()), "nadie devuelve lo ajeno");
                credenciales.revocar(otra.leaseId());
                assertFalse(existe(otra.usuario()));
                credenciales.obtener(d);

                concesiones.decidir(Lab.APROBADOR, "grant-001", Decision.SUSPEND, "incidente");
                long t = System.nanoTime();
                while (suelta.isValid(1) && System.nanoTime() - t < 10_000_000_000L) {
                    Thread.sleep(50);
                }
                System.out.printf("[GO-ENTREGA] concesión suspendida: conexión sin SDK cortada en %d ms%n", (System.nanoTime() - t) / 1_000_000);
                assertFalse(suelta.isValid(1));
                assertThrows(CredencialNegadaException.class, () -> credenciales.obtener(d));
                Thread.sleep(500);
                assertEquals("0", vivas());
            } finally {
                concesiones.decidir(Lab.APROBADOR, "grant-001", Decision.REACTIVATE, "resuelto");
            }
        }
    }

    private static String vivas() throws Exception {
        try (Connection c = lab.admin("gobierno")) {
            return Lab.uno(c, "select count(*) from go_runtime.issued_credential where returned_at is null");
        }
    }

    private static boolean existe(String usuario) throws Exception {
        try (Connection c = lab.admin("postgres")) {
            return "1".equals(Lab.uno(c, "select count(*) from pg_roles where rolname = '" + usuario + "'"));
        }
    }

    /** Con OpenBao Agent real y vidas de segundos: nada se reinicia y ninguna petición falla. */
    @Test
    void el_agente_renueva_y_la_aplicacion_no_lo_nota() throws Exception {
        sh("bao write database/roles/lotes db_name=pg default_ttl=8s max_ttl=8s creation_statements=\"CREATE ROLE \\\"{{name}}\\\" LOGIN PASSWORD '{{password}}'\"");
        sh("VIGENCIA_CERT=20s VIGENCIA_TOKEN=16s sh /pki.sh componente prod tiendapay conciliacion lotes");
        primerCertificado("conciliacion", "spiffe://prod.supergoadmin.io/tiendapay/conciliacion");
        Path id = Files.createDirectories(dir.resolve("identidad"));
        Files.copy(dir.resolve("openbao-ca.pem"), id.resolve("openbao-ca.pem"));
        Files.copy(dir.resolve("conciliacion.crt"), id.resolve("svid.pem"));
        Files.copy(dir.resolve("conciliacion.key"), id.resolve("svid_key.pem"));
        Files.writeString(id.resolve("agente.hcl"), Files.readString(Path.of("../openbao/agente.hcl")).replace("pagos-api", "conciliacion"));
        Instant primero = certificado(id.resolve("svid.pem")).getNotAfter().toInstant();
        try (var agente = new GenericContainer<>("openbao/openbao:2.2.0").withNetwork(RED)
                .withFileSystemBind(id.toString(), "/identidad", BindMode.READ_WRITE)
                .withCreateContainerCmdModifier(c -> c.withUser("0").withEntrypoint("bao")) // dueño de la carpeta compartida
                .withCommand("agent", "-config=/identidad/agente.hcl")) {
            agente.start();
            var proveedor = new ProveedorCredencialOpenBao(sesion(new MaterialMtls(id.resolve("svid.pem"), id.resolve("svid_key.pem"),
                    id.resolve("openbao-ca.pem")), "prod.tiendapay.conciliacion"));
            Set<Object> certificados = new HashSet<>();
            int pedidas = 0;
            CredencialEfimera anterior = null;
            long fin = System.nanoTime() + 50_000_000_000L;
            while (System.nanoTime() < fin) {
                try {
                    CredencialEfimera c = proveedor.obtener(descriptor("lotes"));
                    assertTrue(existe(c.usuario()));
                    if (anterior != null && anterior.expiraEn().isAfter(Instant.now().plusMillis(500))) {
                        assertTrue(existe(anterior.usuario()), "borrado antes de lo que se declaró");
                    }
                    anterior = c;
                } catch (CredencialOpenBaoException e) {
                    throw new AssertionError("petición " + pedidas + "\n" + agente.getLogs(), e);
                }
                pedidas++;
                certificados.add(certificado(id.resolve("svid.pem")).getSerialNumber());
                Thread.sleep(500);
            }
            System.out.println("[GO-PKI] " + pedidas + " credenciales, 0 fallos, " + certificados.size() + " certificados en 50 s");
            assertTrue(certificados.size() >= 3, "certificados: " + certificados.size() + "\n" + agente.getLogs());
            assertTrue(Instant.now().isAfter(primero.plusSeconds(10)), "el primero ya venció");
        }
    }
}
