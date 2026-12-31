package com.jofrantoba.go.adaptador.rotacion;

import com.jofrantoba.go.adaptador.jdbc.FuenteDatosMultiTenantHikari;
import com.jofrantoba.go.adaptador.openbao.ProveedorCredencialOpenBao;
import com.jofrantoba.go.adaptador.openbao.RevocadorCredencialOpenBao;
import com.jofrantoba.go.adaptador.transporte.ModoTransporte;
import com.jofrantoba.go.adaptador.valkey.RegistroGeneracionValkey;
import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.CredencialEnUso;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.ProveedorCredencial;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
import com.jofrantoba.go.cp.proceso.ProgramadorRotacion;
import com.jofrantoba.go.cp.proceso.ResultadoRotacion;
import com.jofrantoba.go.cp.proceso.RotarCredenciales;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;
import redis.clients.jedis.JedisPooled;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Rotación manual y programada <b>sin conexiones huérfanas</b>, contra PostgreSQL + OpenBao +
 * Valkey reales. El criterio se mide en el servidor: 0 sesiones de usuarios anteriores.
 */
class RotacionSinHuerfanasTest {

    private static final String TOKEN = "root";
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static Network net;
    private static GenericContainer<?> pg;
    private static GenericContainer<?> bao;
    private static GenericContainer<?> valkey;
    private static JedisPooled jedis;
    private static RegistroGeneracionValkey registro;
    private static String urlBao;
    private static final AtomicInteger SEC = new AtomicInteger();

    /** Cada prueba usa su empresa: generación, pool y usuarios propios. */
    private final String empresa = "empresa-" + SEC.incrementAndGet();
    private final Set<String> usuarios = ConcurrentHashMap.newKeySet();
    private final List<AutoCloseable> abiertos = new ArrayList<>();
    private String rolBao = "largo";

    @BeforeAll
    static void arriba() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        net = Network.newNetwork();
        pg = new GenericContainer<>(DockerImageName.parse("postgres:16-alpine"))
                .withNetwork(net).withNetworkAliases("pg-lab")
                .withEnv("POSTGRES_PASSWORD", "postgres").withEnv("POSTGRES_DB", "appdb")
                .withExposedPorts(5432)
                .withCopyFileToContainer(MountableFile.forClasspathResource("init-openbao.sql"),
                        "/docker-entrypoint-initdb.d/init.sql")
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));
        bao = new GenericContainer<>(DockerImageName.parse("openbao/openbao:2.2.0"))
                .withNetwork(net).withEnv("BAO_DEV_ROOT_TOKEN_ID", TOKEN)
                .withCommand("server", "-dev", "-dev-listen-address=0.0.0.0:8200")
                .withExposedPorts(8200)
                .waitingFor(Wait.forHttp("/v1/sys/health").forPort(8200).forStatusCode(200));
        valkey = new GenericContainer<>(DockerImageName.parse("valkey/valkey:8.1-alpine")).withExposedPorts(6379);
        org.testcontainers.lifecycle.Startables.deepStart(pg, bao, valkey).join();
        jedis = new JedisPooled(valkey.getHost(), valkey.getMappedPort(6379));
        registro = new RegistroGeneracionValkey(jedis, "go:");
        urlBao = "http://" + bao.getHost() + ":" + bao.getMappedPort(8200);
        post("sys/mounts/database", Map.of("type", "database"));
        post("database/config/pg-lab", Map.of("plugin_name", "postgresql-database-plugin", "allowed_roles", "*",
                "connection_url", "postgresql://{{username}}:{{password}}@pg-lab:5432/appdb?sslmode=disable",
                "username", "postgres", "password", "postgres"));
        rol("largo", "15m");
        rol("corto", "6s");
    }

    @AfterAll
    static void abajo() {
        if (jedis != null) jedis.close();
        for (GenericContainer<?> c : new GenericContainer<?>[]{valkey, bao, pg}) {
            if (c != null) c.stop();
        }
        if (net != null) net.close();
    }

    @AfterEach
    void cerrar() throws Exception {
        for (AutoCloseable c : abiertos) {
            c.close();
        }
    }

    @Test
    void bajo_carga_y_con_dos_replicas_rota_sin_errores_y_sin_sesiones_anteriores() throws Exception {
        FuenteDatosMultiTenantHikari[] replicas = {replica(Duration.ofSeconds(20)), replica(Duration.ofSeconds(20))};
        Queue<String> errores = new ConcurrentLinkedQueue<>();
        AtomicBoolean seguir = new AtomicBoolean(true);
        AtomicInteger ok = new AtomicInteger();
        List<Thread> carga = new ArrayList<>();
        for (int i = 0; i < 12; i++) { // 6 hilos por réplica sobre un pool de 4: hay espera
            FuenteDatosMultiTenantHikari f = replicas[i % 2];
            carga.add(Thread.ofPlatform().start(() -> {
                while (seguir.get()) {
                    try (Connection c = f.getConnection(concesion())) {
                        leer(c);
                        ok.incrementAndGet();
                    } catch (Exception e) {
                        errores.add(e + " / " + e.getCause());
                    }
                }
            }));
        }
        Thread.sleep(1500);
        for (int i = 0; i < 3; i++) {
            Set<String> antes = Set.copyOf(usuarios);
            int previo = ok.get();
            ResultadoRotacion r = rotacion(Duration.ofSeconds(25)).rotar(empresa, "lectura");
            assertTrue(r.completa(), r.toString());
            assertTrue(r.previas() > 0, "había conexiones que rotar");
            assertEquals(0, r.forzadas(), "con préstamos cortos todo drena solo");
            assertEquals(0, sesiones(antes), "sesiones de usuarios anteriores en la BD");
            Thread.sleep(300);
            assertTrue(ok.get() > previo, "la carga siguió durante la rotación");
        }
        seguir.set(false);
        for (Thread t : carga) {
            t.join(40_000);
        }
        assertEquals(List.of(), List.copyOf(errores), "ninguna operación falló");
    }

    @Test
    void una_conexion_que_la_aplicacion_no_devuelve_se_cierra_al_vencer_el_limite() throws Exception {
        FuenteDatosMultiTenantHikari f = replica(Duration.ofSeconds(1));
        Connection olvidada = f.getConnection(concesion());
        leer(olvidada);
        Set<String> antes = Set.copyOf(usuarios);

        ResultadoRotacion r = rotacion(Duration.ofSeconds(15)).rotar(empresa, "lectura");

        assertTrue(r.completa(), r.toString());
        assertEquals(0, sesiones(antes));
        assertThrows(SQLException.class, () -> leer(olvidada));
        try (Connection nueva = f.getConnection(concesion())) {
            leer(nueva);
        }
    }

    @Test
    void la_sesion_de_una_replica_que_no_responde_la_corta_el_plano_de_control() throws Exception {
        // Réplica con la vigilancia detenida: no se entera de la rotación y no drena nada.
        FuenteDatosMultiTenantHikari muda = replica(Duration.ofSeconds(60), Duration.ofHours(1));
        Connection enUso = muda.getConnection(concesion());
        leer(enUso);
        Set<String> antes = Set.copyOf(usuarios);

        ResultadoRotacion r = rotacion(Duration.ofSeconds(1)).rotar(empresa, "lectura");

        assertTrue(r.completa(), r.toString());
        assertEquals(1, r.forzadas());
        assertEquals(0, sesiones(antes));
        // Al volver a pedir, el registro rechaza su generación y la réplica pasa sola a la vigente.
        assertThrows(SQLException.class, () -> leer(enUso));
        enUso.close();
        try (Connection c = muda.getConnection(concesion())) {
            leer(c);
        }
        assertEquals(0, registro.anteriores(empresa, "lectura", registro.actual(empresa, "lectura")).size());
    }

    @Test
    void una_conexion_que_se_estaba_abriendo_durante_la_rotacion_no_queda_huerfana() throws Exception {
        AtomicInteger emisiones = new AtomicInteger();
        CountDownLatch emitida = new CountDownLatch(1);
        CountDownLatch continuar = new CountDownLatch(1);
        ProveedorCredencial real = proveedor();
        FuenteDatosMultiTenantHikari f = replica(Duration.ofSeconds(5), Duration.ofHours(1), d -> {
            CredencialEfimera c = real.obtener(d);
            if (emisiones.incrementAndGet() == 2) { // la 1.ª es la comprobación del pool
                emitida.countDown();
                esperar(continuar);
            }
            return c;
        });
        String[] usuario = new String[1];
        Thread t = Thread.ofPlatform().start(() -> {
            try (Connection c = f.getConnection(concesion())) {
                usuario[0] = uno(c, "select current_user");
            } catch (SQLException e) {
                usuario[0] = "error " + e;
            }
        });
        assertTrue(emitida.await(20, TimeUnit.SECONDS));
        Set<String> antes = Set.copyOf(usuarios);
        ResultadoRotacion r = rotacion(Duration.ofSeconds(5)).rotar(empresa, "lectura");
        continuar.countDown(); // recién ahora intentaría abrir con la credencial vieja
        t.join(40_000);

        assertTrue(r.completa(), r.toString());
        assertFalse(antes.contains(usuario[0]), "abrió con una credencial anterior");
        assertTrue(usuarios.contains(usuario[0]), "resultado: " + usuario[0]);
        assertEquals(0, sesiones(antes));
        assertEquals(0, usuariosExistentes(antes), "la credencial rechazada también se revocó");
    }

    @Test
    void la_emergencia_corta_transacciones_en_curso_sin_esperar() throws Exception {
        FuenteDatosMultiTenantHikari f = replica(Duration.ofSeconds(60));
        Connection enUso = f.getConnection(concesion());
        enUso.setAutoCommit(false);
        leer(enUso);
        Set<String> antes = Set.copyOf(usuarios);
        long t0 = System.nanoTime();
        ResultadoRotacion r = rotacion(Duration.ofMinutes(5)).rotarEmergencia(empresa, "lectura");
        long ms = Duration.ofNanos(System.nanoTime() - t0).toMillis();
        assertTrue(r.completa(), r.toString());
        assertEquals(1, r.forzadas());
        assertTrue(ms < 10_000, "tardó " + ms + " ms");
        assertEquals(0, sesiones(antes));
        assertEquals(0, usuariosExistentes(antes));
    }

    @Test
    void sin_forzar_la_transaccion_termina_tranquila_y_despues_no_queda_nada() throws Exception {
        FuenteDatosMultiTenantHikari f = replica(null);
        Connection enUso = f.getConnection(concesion());
        enUso.setAutoCommit(false);
        leer(enUso);
        Set<String> antes = Set.copyOf(usuarios);
        RotarCredenciales rot = rotacion(null);

        ResultadoRotacion r = rot.rotar(empresa, "lectura");
        assertTrue(r.enDrenaje(), r.toString());
        assertEquals(1, r.restantes());
        Thread.sleep(3000); // varios ciclos de la réplica: ya cambió de pool y nadie cortó la anterior
        try (Connection nueva = f.getConnection(concesion())) {
            assertFalse(antes.contains(uno(nueva, "select current_user")), "lo nuevo usa credencial nueva");
        }
        leer(enUso);
        enUso.commit();
        assertEquals(1, sesiones(antes));
        enUso.close();

        assertTrue(esperarCompleta(rot), rot.estado(empresa, "lectura").toString());
        assertEquals(0, sesiones(antes));
        assertEquals(0, usuariosExistentes(antes));
    }

    @Test
    void lo_pendiente_se_puede_forzar_despues_sin_afectar_a_las_conexiones_nuevas() throws Exception {
        FuenteDatosMultiTenantHikari f = replica(null);
        Connection vieja = f.getConnection(concesion());
        vieja.setAutoCommit(false);
        leer(vieja);
        Set<String> antes = Set.copyOf(usuarios);
        RotarCredenciales rot = rotacion(null);
        long g = rot.rotar(empresa, "lectura").generacion();
        Thread.sleep(1500);
        try (Connection nueva = f.getConnection(concesion())) {
            ResultadoRotacion r = rot.forzarCierre(empresa, "lectura");
            assertTrue(r.completa(), r.toString());
            assertEquals(1, r.forzadas());
            assertEquals(g, r.generacion());
            assertEquals(0, sesiones(antes));
            assertThrows(SQLException.class, () -> leer(vieja));
            leer(nueva);
        }
    }

    @Test
    void una_credencial_estatica_en_uso_la_cierra_la_replica_al_forzar() throws Exception {
        FuenteDatosMultiTenantHikari f = replica(null, Duration.ofMillis(200),
                d -> new CredencialEfimera("postgres", "postgres".toCharArray(), "", Instant.now().plusSeconds(900)));
        Connection vieja = f.getConnection(concesion());
        leer(vieja);
        RotarCredenciales rot = rotacion(null);
        assertTrue(rot.rotar(empresa, "lectura").enDrenaje());
        ResultadoRotacion r = rot.forzarCierre(empresa, "lectura");
        assertTrue(r.completa(), r.toString());
        assertEquals(1, r.forzadas());
        assertThrows(SQLException.class, () -> leer(vieja));
        try (Connection nueva = f.getConnection(concesion())) {
            leer(nueva); // el mismo usuario sigue sirviendo
        }
    }

    private boolean esperarCompleta(RotarCredenciales rot) throws InterruptedException {
        long fin = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (!rot.estado(empresa, "lectura").completa()) {
            if (System.nanoTime() > fin) {
                return false;
            }
            Thread.sleep(250);
        }
        return true;
    }

    @Test
    void la_programada_rota_sola_y_no_deja_sesiones_anteriores() throws Exception {
        FuenteDatosMultiTenantHikari f = replica(Duration.ofSeconds(5));
        try (Connection c = f.getConnection(concesion())) {
            leer(c);
        }
        Set<String> antes = Set.copyOf(usuarios);
        Queue<String> actas = new ConcurrentLinkedQueue<>();
        CountDownLatch dos = new CountDownLatch(2);
        try (ProgramadorRotacion p = new ProgramadorRotacion(rotacion(Duration.ofSeconds(8)), registro, (r, e) -> {
            actas.add(e != null ? e.toString() : r.completa() ? "completa" : r.toString());
            dos.countDown();
        })) {
            p.programar(empresa, "lectura", Duration.ofSeconds(2));
            assertTrue(dos.await(30, TimeUnit.SECONDS));
        }
        assertTrue(actas.stream().allMatch("completa"::equals), actas.toString());
        assertEquals(0, sesiones(antes));
    }

    @Test
    void sin_retiro_preventivo_la_conexion_queda_abierta_pero_inservible() throws Exception {
        // Reproduce la brecha original: abre con una credencial de 6 s y la usa después de vencer.
        rolBao = "corto";
        CredencialEfimera cred = proveedor().obtener(descriptor());
        try (Connection c = DriverManager.getConnection(urlPg(), cred.usuario(), new String(cred.secreto()))) {
            leer(c);
            long fin = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (usuariosExistentes(Set.of(cred.usuario())) > 0 && System.nanoTime() < fin) {
                Thread.sleep(250);
            }
            assertTrue(c.isValid(2), "la validación del pool la daría por buena");
            SQLException e = assertThrows(SQLException.class, () -> leer(c));
            System.out.println("[brecha] SQLSTATE tras vencer el TTL: " + e.getSQLState());
        }
    }

    @Test
    void el_pool_retira_cada_conexion_antes_de_que_venza_su_credencial() throws Exception {
        rolBao = "corto";
        FuenteDatosMultiTenantHikari f = new FuenteDatosMultiTenantHikari((e, r) -> Optional.of(descriptor()),
                proveedor(), new PropagadorIdentidadPostgres(), 1); // también sin rotación configurada
        abiertos.add(f);
        Set<String> usados = ConcurrentHashMap.newKeySet();
        long fin = System.nanoTime() + Duration.ofSeconds(20).toNanos(); // más de 3 veces el TTL
        while (System.nanoTime() < fin) {
            try (Connection c = f.getConnection(concesion())) {
                leer(c); // fallaría con la credencial vencida
                usados.add(uno(c, "select current_user"));
            }
            Thread.sleep(20);
        }
        assertTrue(usados.size() >= 3, "usuarios sucesivos: " + usados.size());
    }

    @Test
    void valkey_nunca_acepta_una_generacion_vieja_tras_avanzar() throws Exception {
        List<Thread> hilos = new ArrayList<>();
        Queue<CredencialEnUso> aceptadasTarde = new ConcurrentLinkedQueue<>();
        AtomicInteger n = new AtomicInteger();
        AtomicBoolean seguir = new AtomicBoolean(true);
        AtomicBoolean avanzada = new AtomicBoolean();
        for (int i = 0; i < 8; i++) {
            hilos.add(Thread.ofPlatform().start(() -> {
                while (seguir.get()) {
                    boolean tarde = avanzada.get();
                    CredencialEnUso u = new CredencialEnUso("c" + n.incrementAndGet(), empresa, "lectura", 0, "u", "l", "r");
                    if (registro.registrar(u) && tarde) {
                        aceptadasTarde.add(u);
                    }
                }
            }));
        }
        Thread.sleep(300);
        long g = registro.avanzar(empresa, "lectura");
        avanzada.set(true);
        int foto = registro.anteriores(empresa, "lectura", g).size();
        Thread.sleep(500);
        seguir.set(false);
        for (Thread t : hilos) {
            t.join();
        }
        assertTrue(foto > 0);
        assertEquals(0, aceptadasTarde.size());
        assertEquals(foto, registro.anteriores(empresa, "lectura", g).size(), "la foto tras avanzar es definitiva");
        assertTrue(registro.avanzar(empresa, "lectura") > g);
        assertNotEquals(registro.tomarTurno(empresa, "x", Duration.ofSeconds(5)),
                registro.tomarTurno(empresa, "x", Duration.ofSeconds(5)), "un solo turno");
    }

    // --- montaje ---

    private FuenteDatosMultiTenantHikari replica(Duration drenaje) {
        return replica(drenaje, Duration.ofMillis(200));
    }

    private FuenteDatosMultiTenantHikari replica(Duration drenaje, Duration intervalo) {
        return replica(drenaje, intervalo, proveedor());
    }

    private FuenteDatosMultiTenantHikari replica(Duration drenaje, Duration intervalo, ProveedorCredencial prov) {
        FuenteDatosMultiTenantHikari f = new FuenteDatosMultiTenantHikari((e, r) -> Optional.of(descriptor()), prov,
                new PropagadorIdentidadPostgres(), 4, ModoTransporte.PLANO, null,
                new OpcionesRotacion(registro, revocador(), "replica-" + abiertos.size(), intervalo, drenaje));
        abiertos.add(f);
        return f;
    }

    /** Anota los usuarios emitidos para poder buscarlos después en la BD. */
    private ProveedorCredencial proveedor() {
        ProveedorCredencialOpenBao real = new ProveedorCredencialOpenBao(urlBao, TOKEN, HTTP, Duration.ofSeconds(10));
        return d -> {
            CredencialEfimera c = real.obtener(d);
            usuarios.add(c.usuario());
            return c;
        };
    }

    private RevocadorCredencialOpenBao revocador() {
        return new RevocadorCredencialOpenBao(urlBao, TOKEN, HTTP, Duration.ofSeconds(10));
    }

    private RotarCredenciales rotacion(Duration limite) {
        return new RotarCredenciales(registro, (e, r) -> Optional.of(descriptor()), revocador(),
                new TerminadorSesionesJdbc(d -> admin()), null, limite);
    }

    private Descriptor descriptor() {
        return new Descriptor("d", empresa, "lectura", "POSTGRESQL", pg.getHost(), pg.getMappedPort(5432),
                "appdb", "SET_ROLE", "openbao:database/creds/" + rolBao);
    }

    private Concesion concesion() {
        return new Concesion("c", empresa, "lectura", "ana@" + empresa, Instant.now(), Instant.now().plusSeconds(900));
    }

    private static String urlPg() {
        return "jdbc:postgresql://" + pg.getHost() + ":" + pg.getMappedPort(5432) + "/appdb";
    }

    private static Connection admin() throws SQLException {
        return DriverManager.getConnection(urlPg(), "postgres", "postgres");
    }

    /** Sesiones de esos usuarios, más las que quedaron sin dueño al borrarse su usuario. */
    private static int sesiones(Set<String> us) throws SQLException {
        try (Connection c = admin()) {
            return Integer.parseInt(uno(c, "select count(*) from pg_stat_activity where usename in (" + lista(us)
                    + ") or (usesysid is not null and usesysid not in (select oid from pg_roles))"));
        }
    }

    private static int usuariosExistentes(Set<String> us) throws SQLException {
        try (Connection c = admin()) {
            return Integer.parseInt(uno(c, "select count(*) from pg_roles where rolname in (" + lista(us) + ")"));
        }
    }

    private static String lista(Set<String> us) {
        return "'" + String.join("','", us) + "'";
    }

    private static void leer(Connection c) throws SQLException {
        assertEquals("uno", uno(c, "select dato from t_demo where id = 1"));
    }

    private static String uno(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static void esperar(CountDownLatch l) {
        try {
            l.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void rol(String nombre, String ttl) throws Exception {
        post("database/roles/" + nombre, Map.of("db_name", "pg-lab",
                "creation_statements", "CREATE ROLE \"{{name}}\" WITH LOGIN PASSWORD '{{password}}' "
                        + "VALID UNTIL '{{expiration}}'; GRANT rol_app_lectura TO \"{{name}}\";",
                "revocation_statements", "REVOKE rol_app_lectura FROM \"{{name}}\"; DROP ROLE IF EXISTS \"{{name}}\";",
                "default_ttl", ttl, "max_ttl", "1h"));
    }

    private static void post(String ruta, Map<String, String> cuerpo) throws Exception {
        HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(urlBao + "/v1/" + ruta))
                .header("X-Vault-Token", TOKEN)
                .POST(HttpRequest.BodyPublishers.ofString(new ObjectMapper().writeValueAsString(cuerpo))).build(),
                HttpResponse.BodyHandlers.ofString());
        assertTrue(r.statusCode() < 300, ruta + " -> " + r.statusCode() + " " + r.body());
    }
}
