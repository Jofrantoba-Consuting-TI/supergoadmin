package com.jofrantoba.go.gobierno;

import com.jofrantoba.go.adaptador.definicion.RepositorioDefinicionPoolJdbc;
import com.jofrantoba.go.adaptador.gobierno.ClienteGobiernoHttp;
import com.jofrantoba.go.adaptador.gobierno.MaterialMtls;
import com.jofrantoba.go.adaptador.jdbc.FuenteDatosMultiTenantHikari;
import com.jofrantoba.go.contracts.dto.AmbitoAcceso;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.IdentidadVerificada;
import com.jofrantoba.go.contracts.puerto.VerificadorIdentidad;
import com.jofrantoba.go.cp.adaptador.ListaRevocacionEnMemoria;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
import com.jofrantoba.go.cp.adaptador.PublicadorAuditoriaEnMemoria;
import com.jofrantoba.go.cp.adaptador.RegistroConcesionCifradoEnMemoria;
import com.jofrantoba.go.cp.proceso.AccesoDenegadoException;
import com.jofrantoba.go.cp.proceso.ProcesoAuditoria;
import com.jofrantoba.go.cp.proceso.ProcesoConcesion;
import com.jofrantoba.go.gobierno.control.ServidorGobierno;
import com.jofrantoba.go.gobierno.proceso.Actor;
import com.jofrantoba.go.gobierno.proceso.ProcesoAutorizar;
import com.jofrantoba.go.gobierno.proceso.ProcesoConcesiones;
import com.jofrantoba.go.gobierno.proceso.ProcesoConcesiones.Decision;
import com.jofrantoba.go.gobierno.proceso.ProcesoDefiniciones;
import com.jofrantoba.go.gobierno.repositorio.Bd;
import com.jofrantoba.go.sdk.ClienteGo;
import com.jofrantoba.go.sdk.SesionGo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P0-03 de punta a punta: PostgreSQL, el servicio con mTLS y el SDK reales. Paridad con GobiernoE2E de .NET. */
class GobiernoE2ETest {

    private static final byte[] K = "clave-lab-32-bytes-xxxxxxxxxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final Duration TTL = Duration.ofMinutes(10);
    private static final String RW = "read-write";

    @TempDir
    static Path dir;
    private static Lab lab;
    private static Certificados ca;
    private static MaterialMtls servidor;
    private static MaterialMtls pagos;
    private static MaterialMtls reportes;
    private static MaterialMtls conciliacion;
    private static int n;

    private String base;
    private Bd bd;
    private ProcesoDefiniciones yaml;
    private ProcesoConcesiones concesiones;
    private ServidorGobierno servicio;
    private final List<AutoCloseable> abiertos = new ArrayList<>();
    private final PublicadorAuditoriaEnMemoria eventos = new PublicadorAuditoriaEnMemoria();

    @BeforeAll
    static void arriba() throws Exception {
        lab = new Lab();
        try (Connection c = lab.admin("postgres"); var s = c.createStatement()) {
            s.execute("CREATE ROLE app LOGIN PASSWORD 'app'");
            s.execute("CREATE DATABASE operaciones");
            s.execute("CREATE DATABASE operaciones2");
            s.execute("CREATE DATABASE reportes");
        }
        ca = new Certificados(dir.resolve("pki"), "ca");
        servidor = ca.emitir("servidor", "dns:localhost,ip:127.0.0.1,uri:spiffe://prod.supergoadmin.io/go/gobierno");
        pagos = ca.emitir("pagos", "uri:spiffe://prod.supergoadmin.io/tiendapay/pagos-api");
        reportes = ca.emitir("reportes", "uri:spiffe://prod.supergoadmin.io/tiendapay/reportes-api");
        conciliacion = ca.emitir("conciliacion", "uri:spiffe://prod.supergoadmin.io/tiendapay/conciliacion");
    }

    @AfterAll
    static void abajo() {
        lab.close();
    }

    @BeforeEach
    void iniciar() throws Exception {
        base = "e2e" + ++n;
        bd = lab.gobierno(base);
        yaml = new ProcesoDefiniciones(bd);
        concesiones = new ProcesoConcesiones(bd);
        importar(Lab.ejemplo());
        importar(java.nio.file.Files.readString(Path.of("../ejemplos/reportes.yaml")));
        concesiones.aprobarPolitica(Lab.APROBADOR, "operaciones", RW, 1, "revisada");
        concesiones.aprobarPolitica(Lab.APROBADOR, "reportes", "read-only", 1, "revisada");
        for (String g : List.of("grant-001", "grant-002", "grant-003")) {
            concesiones.decidir(Lab.APROBADOR, g, Decision.APPROVE, "necesaria");
        }
        servicio = servir(0, Duration.ofSeconds(3));
    }

    @AfterEach
    void cerrar() throws Exception {
        for (AutoCloseable a : abiertos.reversed()) {
            a.close();
        }
        servicio.close();
    }

    private void importar(String y) {
        yaml.importar(Lab.ADMIN, y.replace("host: db-prod", "host: 127.0.0.1").replace("port: 5432", "port: " + lab.pg.getMappedPort(5432)), false);
    }

    /** Un token por persona: {@code usuario|empresa|rol,rol}. La firma ya la prueba VerificadorIdentidadJwtTest. */
    static final VerificadorIdentidad IDP = t -> {
        String[] p = t.split("\\|");
        if (p.length != 3) {
            throw new VerificadorIdentidad.IdentidadRechazadaException("token de identidad rechazado", null);
        }
        return new IdentidadVerificada(p[0], p[1], Set.of(p[2].split(",")), Instant.now().minusSeconds(1), Instant.now().plusSeconds(600));
    };

    private ServidorGobierno servir(int puerto, Duration vigencia) throws Exception {
        ServidorGobierno s = new ServidorGobierno(new ProcesoAutorizar(bd, vigencia), concesiones, yaml, null, IDP, servidor, puerto, 0);
        s.iniciar();
        return s;
    }

    private ClienteGobiernoHttp gobierno(MaterialMtls quien) {
        return new ClienteGobiernoHttp(URI.create("https://localhost:" + servicio.puertoAplicaciones()), quien);
    }

    private ClienteGo aplicacion(MaterialMtls quien) {
        return aplicacion(quien, true);
    }

    /** Las dos aplicaciones usan <b>exactamente la misma configuración</b>; solo cambia su certificado. */
    private ClienteGo aplicacion(MaterialMtls quien, boolean gobernada) {
        PGSimpleDataSource central = new PGSimpleDataSource();
        central.setUrl(lab.url(base));
        central.setUser("postgres");
        central.setPassword("postgres");
        var definiciones = new RepositorioDefinicionPoolJdbc(central);
        var fuente = new FuenteDatosMultiTenantHikari(definiciones,
                d -> new CredencialEfimera("app", "app".toCharArray(), "", Instant.now().plusSeconds(3600)), new PropagadorIdentidadPostgres(), 3);
        ClienteGo.Builder b = ClienteGo.builder().fuente(fuente).verificador(IDP).auditoria(new ProcesoAuditoria(eventos, K))
                .concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K), new ListaRevocacionEnMemoria()))
                .vigilarSesiones(Duration.ofMillis(200));
        ClienteGo go = (gobernada ? b.gobierno(gobierno(quien)) : b).construir();
        abiertos.add(fuente);
        abiertos.add(go);
        return go;
    }

    private static final String ANA = "ana|norte|operaciones:read-write,reportes:read-only,reportes:read-write";

    private static String bd(SesionGo s) throws SQLException {
        return Lab.uno(s.conexion(), "select current_database()");
    }

    private static boolean sirve(SesionGo s) {
        try {
            return bd(s) != null;
        } catch (SQLException e) {
            return false;
        }
    }

    private static void esperarCorte(SesionGo s, String que) throws InterruptedException {
        long t = System.nanoTime();
        while (sirve(s) && System.nanoTime() - t < 8_000_000_000L) {
            Thread.sleep(50);
        }
        System.out.printf("[GO-GOBIERNO] %s: cortada en %d ms%n", que, (System.nanoTime() - t) / 1_000_000);
        assertFalse(sirve(s), que);
        assertFalse(s.permite("PAGO_REGISTRAR"));
    }

    private static void denegada(ClienteGo go, String token, String servicio, String perfil) {
        assertThrows(AccesoDenegadoException.class, () -> go.abrirSesionConToken(token, servicio, perfil, TTL), servicio + "/" + perfil);
    }

    @Test
    void copiar_la_configuracion_de_otra_aplicacion_no_da_acceso() throws Exception {
        // Antes: sin gobierno, el componente de reportes abre la base de pagos porque la usuaria tiene el rol.
        try (SesionGo s = aplicacion(reportes, false).abrirSesionConToken(ANA, "operaciones", RW, TTL)) {
            System.out.println("[GO-GOBIERNO] antes: reportes-api abre " + bd(s));
        }
        ClienteGo de = aplicacion(pagos);
        ClienteGo copia = aplicacion(reportes);
        try (SesionGo s = de.abrirSesionConToken(ANA, "operaciones", RW, TTL)) {
            assertEquals("operaciones", bd(s));
            assertTrue(s.permite("PAGO_REGISTRAR"));
            assertFalse(s.permite("PAGO_ANULAR"));
        }
        // La matriz 6.1 de la especificación.
        denegada(copia, ANA, "operaciones", RW);
        denegada(copia, ANA, "reportes", RW);
        denegada(de, ANA, "reportes", "read-only");
        try (SesionGo s = copia.abrirSesionConToken(ANA, "reportes", "read-only", TTL)) {
            assertEquals("reportes", bd(s), "el servicio 'reportes' lo atiende la fuente 'reportes-prod'");
            assertEquals("reportes-prod", s.concesion().fuente());
        }
        denegada(de, "omar|otra|operaciones:read-write", "operaciones", RW);
        denegada(de, "eva|norte|reportes:read-only", "operaciones", RW); // la aplicación puede, la usuaria no
        assertTrue(eventos.eventos().stream().anyMatch(e -> e.accion().equals("APLICACION_DENEGADA") && e.usuarioFinal().equals("ana")));
        try (Connection c = lab.admin(base)) {
            assertEquals("sin concesión para tiendapay/reportes-api en prod", Lab.uno(c, "SELECT detail FROM go_audit.audit_event WHERE actor LIKE"
                    + " '%reportes-api' AND result = 'denied' AND resource = 'norte/operaciones/read-write'"));
        }
    }

    @Test
    void sin_un_certificado_valido_no_se_entra() throws Exception {
        List<AmbitoAcceso> a = List.of(new AmbitoAcceso("norte", "operaciones", RW, false));
        assertTrue(gobierno(pagos).autorizar(a).getFirst().isPresent());
        MaterialMtls falsa = new Certificados(dir.resolve("otra-pki"), "otra").emitir("falsa", "uri:spiffe://prod.supergoadmin.io/tiendapay/pagos-api");
        assertThrows(IllegalStateException.class, () -> gobierno(falsa).autorizar(a), "misma identidad, otra CA");
        assertThrows(IllegalStateException.class, () -> gobierno(ca.emitir("doble",
                "uri:spiffe://prod.supergoadmin.io/tiendapay/reportes-api,uri:spiffe://prod.supergoadmin.io/tiendapay/pagos-api")).autorizar(a), "dos identidades");
        assertThrows(IllegalStateException.class, () -> gobierno(ca.emitir("sin", "dns:pagos-api")).autorizar(a), "sin identidad");
        assertTrue(gobierno(ca.emitir("nueva", "uri:spiffe://prod.supergoadmin.io/tiendapay/desconocida")).autorizar(a).getFirst().isEmpty());
        var tls = javax.net.ssl.SSLContext.getInstance("TLS");
        tls.init(null, new javax.net.ssl.TrustManager[]{confiada()}, null);
        try (HttpClient h = HttpClient.newBuilder().sslContext(tls).build()) {
            assertThrows(java.io.IOException.class, () -> h.send(HttpRequest.newBuilder(URI.create("https://localhost:" + servicio.puertoAplicaciones()
                    + "/v1/authorizations")).POST(HttpRequest.BodyPublishers.ofString("{\"scopes\":[]}")).build(), HttpResponse.BodyHandlers.ofString()), "sin certificado");
        }
    }

    private static javax.net.ssl.TrustManager confiada() throws Exception {
        var ks = java.security.KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        try (var in = java.nio.file.Files.newInputStream(dir.resolve("pki/ca.crt"))) {
            ks.setCertificateEntry("ca", java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(in));
        }
        var f = javax.net.ssl.TrustManagerFactory.getInstance("PKIX");
        f.init(ks);
        return f.getTrustManagers()[0];
    }

    /** Cada corte afecta solo a quien corresponde: la otra aplicación sigue trabajando. */
    private void corta(String que, Runnable accion) throws Exception {
        ClienteGo go = aplicacion(pagos);
        SesionGo s = go.abrirSesionConToken(ANA, "operaciones", RW, TTL);
        SesionGo otra = aplicacion(reportes).abrirSesionConToken(ANA, "reportes", "read-only", TTL);
        accion.run();
        esperarCorte(s, que);
        denegada(go, ANA, "operaciones", RW);
        assertTrue(sirve(otra), que + ": la otra aplicación no se afecta");
        assertTrue(eventos.eventos().stream().anyMatch(e -> e.accion().equals("SESION_CORTADA:sin_autorizacion")));
        otra.close();
    }

    private static String con(String kind, String spec) {
        return "apiVersion: governance.supergoadmin.io/v1alpha1\nkind: " + kind + "\nspec: " + spec;
    }

    @Test
    void suspender_o_revocar_la_concesion() throws Exception {
        corta("concesión suspendida", () -> concesiones.decidir(Lab.APROBADOR, "grant-001", Decision.SUSPEND, "incidente"));
        concesiones.decidir(Lab.APROBADOR, "grant-001", Decision.REACTIVATE, "resuelto");
        corta("concesión revocada", () -> concesiones.decidir(Lab.ADMIN, "grant-001", Decision.REVOKE, "fin"));
    }

    @Test
    void apagar_el_componente_o_su_identidad() throws Exception {
        corta("componente apagado", () -> importar(con("Workload", "{application: tiendapay, workload: pagos-api, active: false}")));
        importar(con("Workload", "{application: tiendapay, workload: pagos-api, active: true}"));
        corta("identidad retirada", () -> importar(con("Workload", "{application: tiendapay, workload: pagos-api, identities: []}")));
        importar(con("Workload", "{application: tiendapay, workload: pagos-api, identities: [{environment: prod, spiffeId: \"spiffe://prod.supergoadmin.io/tiendapay/pagos-api\"}]}"));
        denegada(aplicacion(pagos), ANA, "operaciones", RW); // volver a registrarla no recupera lo aprobado
    }

    @Test
    void cambiar_el_destino_exige_aprobar_de_nuevo() throws Exception {
        corta("destino cambiado", () -> importar(con("DataSource", "{tenant: norte, dataSource: operaciones, engine: POSTGRESQL, host: db-prod, port: 5432, database: operaciones2, connectionLimit: 20}")
                .replace("db-prod", "127.0.0.1")));
        concesiones.decidir(Lab.APROBADOR, "grant-001", Decision.SUSPEND, "cambió la base");
        concesiones.decidir(Lab.APROBADOR, "grant-001", Decision.REACTIVATE, "migración revisada");
        try (SesionGo s = aplicacion(pagos).abrirSesionConToken(ANA, "operaciones", RW, TTL)) {
            assertEquals("operaciones2", bd(s));
        }
    }

    @Test
    void apagar_la_aplicacion_o_la_empresa_corta_todo_lo_suyo() throws Exception {
        for (String y : List.of(con("Application", "{application: tiendapay, organization: grupo-norte, active: %s}"),
                con("Tenant", "{tenant: norte, organization: grupo-norte, active: %s}"),
                con("DatabaseService", "{databaseService: operaciones, active: %s}"))) {
            SesionGo s = aplicacion(pagos).abrirSesionConToken(ANA, "operaciones", RW, TTL);
            importar(y.formatted("false"));
            esperarCorte(s, y.lines().skip(1).findFirst().orElseThrow() + " apagado");
            importar(y.formatted("true"));
        }
    }

    @Test
    void recortar_la_politica_rige_ya_y_ampliarla_exige_aprobar_la_concesion() throws Exception {
        ClienteGo go = aplicacion(pagos);
        SesionGo s = go.abrirSesionConToken(ANA, "operaciones", RW, TTL);
        importar(con("RolePolicy", "{databaseService: operaciones, accessProfile: read-write, operations: [PAGO_CONSULTAR, PAGO_ANULAR]}"));
        Thread.sleep(600);
        assertTrue(s.permite("PAGO_REGISTRAR"), "un borrador no cambia nada");
        concesiones.aprobarPolitica(Lab.APROBADOR, "operaciones", RW, 2, "revisada");
        esperarCorte(s, "política recortada");
        try (SesionGo t = go.abrirSesionConToken(ANA, "operaciones", RW, TTL)) {
            assertTrue(t.permite("PAGO_CONSULTAR"));
            assertFalse(t.permite("PAGO_REGISTRAR"));
            assertFalse(t.permite("PAGO_ANULAR"), "lo agregado no estaba en lo que se aprobó");
        }
    }

    @Test
    void sin_plano_de_control_nada_se_extiende_y_al_volver_conserva_todo() throws Exception {
        ClienteGo go = aplicacion(pagos);
        SesionGo s = go.abrirSesionConToken(ANA, "operaciones", RW, TTL);
        concesiones.decidir(Lab.APROBADOR, "grant-002", Decision.REVOKE, "fin");
        int puerto = servicio.puertoAplicaciones();
        servicio.close();
        Thread.sleep(500);
        assertTrue(sirve(s), "una caída breve no molesta");
        go.abrirSesionConToken(ANA, "operaciones", RW, TTL).close();
        esperarCorte(s, "plano de control caído (vigencia 3 s)");
        assertThrows(IllegalStateException.class, () -> go.abrirSesionConToken(ANA, "operaciones", RW, TTL));
        servicio = servir(puerto, Duration.ofSeconds(3));
        try (SesionGo t = go.abrirSesionConToken(ANA, "operaciones", RW, TTL)) {
            assertTrue(sirve(t));
        }
        denegada(aplicacion(reportes), ANA, "reportes", "read-only"); // lo revocado sigue revocado
    }

    @Test
    void un_proceso_por_lotes_entra_con_su_propia_identidad() throws Exception {
        ClienteGo go = aplicacion(conciliacion);
        try (SesionGo s = go.abrirSesionMaquina("norte", "operaciones", RW, TTL)) {
            assertEquals("workload:tiendapay/conciliacion", s.concesion().usuarioFinal());
            assertEquals("operaciones", bd(s));
        }
        denegada(go, ANA, "operaciones", RW); // su concesión no sirve para actuar por un usuario
        assertThrows(AccesoDenegadoException.class, () -> aplicacion(pagos).abrirSesionMaquina("norte", "operaciones", RW, TTL),
                "ni la de pagos para prescindir de él");
    }

    @Test
    void renovar_el_certificado_no_exige_reiniciar() throws Exception {
        MaterialMtls m = ca.emitir("rota", "uri:spiffe://prod.supergoadmin.io/tiendapay/reportes-api");
        List<AmbitoAcceso> a = List.of(new AmbitoAcceso("norte", "operaciones", RW, false));
        assertTrue(gobierno(m).autorizar(a).getFirst().isEmpty());
        Thread.sleep(2000);
        ca.emitir("rota", "uri:spiffe://prod.supergoadmin.io/tiendapay/pagos-api"); // mismos archivos, otro contenido
        assertTrue(gobierno(m).autorizar(a).getFirst().isPresent());
    }

    @Test
    void la_api_de_personas_exige_token_y_roles() throws Exception {
        var tls = javax.net.ssl.SSLContext.getInstance("TLS");
        tls.init(null, new javax.net.ssl.TrustManager[]{confiada()}, null);
        try (HttpClient h = HttpClient.newBuilder().sslContext(tls).build()) {
            assertEquals(401, pedir(h, "GET", "/v1/export", null, "").statusCode());
            assertEquals(403, pedir(h, "GET", "/v1/export", "dora|norte|go-solicitante", "").statusCode());
            var e = pedir(h, "GET", "/v1/export", "ada|*|go-admin", "");
            assertEquals(200, e.statusCode());
            var i = pedir(h, "POST", "/v1/import?dryRun=true", "ada|*|go-admin", e.body());
            assertEquals("[]", i.body().replaceAll(".*\"changes\":(\\[.*?]).*", "$1"), i.body());
            assertEquals(400, pedir(h, "POST", "/v1/import", "ada|*|go-admin", "a: [").statusCode());
            String pedido = Lab.ejemplo().substring(Lab.ejemplo().lastIndexOf("apiVersion")).replace("ServiceGrant", "ServiceGrantRequest").replace("  name: grant-001\n", "");
            var g = pedir(h, "POST", "/v1/grants", "dora|norte|go-solicitante", pedido);
            assertEquals(200, g.statusCode(), g.body());
            String nombre = g.body().replaceAll(".*\"name\":\"(.*?)\".*", "$1");
            assertEquals(403, pedir(h, "POST", "/v1/grants/" + nombre + "/approve", "dora|norte|go-solicitante,go-aprobador", "{\"reason\":\"x\"}").statusCode());
            assertEquals(200, pedir(h, "POST", "/v1/grants/" + nombre + "/approve", "carla|norte|go-aprobador", "{\"reason\":\"x\"}").statusCode());
            assertEquals("[]", pedir(h, "GET", "/v1/grants", "omar|otra|go-aprobador", "").body());
            assertTrue(pedir(h, "GET", "/v1/grants?state=active", "carla|norte|go-aprobador", "").body().contains(nombre));
            assertEquals(404, pedir(h, "POST", "/v1/authorizations", "ada|*|go-admin", "{}").statusCode());
        }
        try (Connection c = lab.admin(base)) {
            assertEquals("2", Lab.uno(c, "SELECT count(*) FROM go_audit.audit_event WHERE actor = 'dora' AND result = 'denied'"));
        }
    }

    private HttpResponse<String> pedir(HttpClient h, String metodo, String ruta, String token, String cuerpo) throws Exception {
        var b = HttpRequest.newBuilder(URI.create("https://localhost:" + servicio.puertoPersonas() + ruta)).method(metodo, HttpRequest.BodyPublishers.ofString(cuerpo));
        return h.send((token == null ? b : b.header("Authorization", "Bearer " + token)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
