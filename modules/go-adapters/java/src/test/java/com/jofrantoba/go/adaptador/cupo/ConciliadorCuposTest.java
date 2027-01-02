package com.jofrantoba.go.adaptador.cupo;

import com.jofrantoba.go.adaptador.jdbc.FuenteDatosMultiTenantHikari;
import com.jofrantoba.go.adaptador.rotacion.TerminadorSesionesJdbc;
import com.jofrantoba.go.adaptador.transporte.ModoTransporte;
import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.dto.Fuentes;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.lifecycle.Startables;
import redis.clients.jedis.JedisPooled;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * El lugar de una réplica que deja de responder sigue ocupado hasta comprobar en PostgreSQL que su sesión se
 * cerró, y el límite por servidor suma a todas las empresas. Paridad con ConciliadorE2E de .NET.
 */
class ConciliadorCuposTest {

    private static final Duration CORTA = Duration.ofSeconds(1);
    private static GenericContainer<?> pg;
    private static GenericContainer<?> valkey;
    private static JedisPooled jedis;
    private static Connection admin;

    @BeforeAll
    static void arriba() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        pg = new GenericContainer<>("postgres:16-alpine").withEnv("POSTGRES_PASSWORD", "postgres").withExposedPorts(5432)
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));
        valkey = new GenericContainer<>("valkey/valkey:8.1-alpine").withExposedPorts(6379);
        Startables.deepStart(pg, valkey).join();
        jedis = new JedisPooled(valkey.getHost(), valkey.getMappedPort(6379));
        admin = DriverManager.getConnection(url(pg.getMappedPort(5432)), "postgres", "postgres");
        for (String u : List.of("app", "u1", "u2")) {
            sql("create role " + u + " login password 'app'");
        }
    }

    @AfterAll
    static void abajo() throws Exception {
        if (admin != null) admin.close();
        if (jedis != null) jedis.close();
        if (valkey != null) valkey.stop();
        if (pg != null) pg.stop();
    }

    @BeforeEach
    void limpio() {
        jedis.flushAll();
        control(jedis, 1, CORTA).declararLibroNuevo();
    }

    private static String url(int puerto) {
        return "jdbc:postgresql://127.0.0.1:" + puerto + "/postgres";
    }

    private static void sql(String q) throws SQLException {
        try (Statement s = admin.createStatement()) {
            s.execute(q);
        }
    }

    private static int abiertas(String usuario) throws SQLException {
        try (Statement s = admin.createStatement();
             var r = s.executeQuery("select count(*) from pg_stat_activity where usename = '" + usuario + "'")) {
            r.next();
            return r.getInt(1);
        }
    }

    private static Descriptor descriptor(String empresa, String rol, int puerto) {
        return new Descriptor("d", empresa, rol, "POSTGRESQL", "127.0.0.1", puerto, "postgres", "SET_ROLE", "x");
    }

    private static ControlCuposValkey control(JedisPooled j, long limite, Duration vigencia) {
        return new ControlCuposValkey(j, limite, "go:", vigencia).reteniendoInciertos();
    }

    private static ConciliadorCupos conciliador() {
        return new ConciliadorCupos(control(jedis, 1, CORTA),
                (e, r) -> Optional.of(descriptor(e, r, pg.getMappedPort(5432))),
                new TerminadorSesionesJdbc(d -> DriverManager.getConnection(url(d.puerto()), "postgres", "postgres")));
    }

    private static FuenteDatosMultiTenantHikari replica(JedisPooled j, int puerto, String usuario, OpcionesCupo cupo) {
        return new FuenteDatosMultiTenantHikari((e, r) -> Optional.of(descriptor(e, r, puerto)),
                d -> new CredencialEfimera(usuario, "app".toCharArray(), "", Instant.now().plusSeconds(3600)),
                new PropagadorIdentidadPostgres(), 10, ModoTransporte.PLANO, null, null, cupo);
    }

    private static Connection abrir(FuenteDatosMultiTenantHikari f, String empresa) {
        return f.getConnection(new Concesion("c", empresa, "lectura", "ana", Instant.now(), Instant.now().plusSeconds(900)));
    }

    private static void esperar(Callable<Boolean> que) throws Exception {
        long fin = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!que.call()) {
            assertTrue(System.nanoTime() < fin, "no ocurrió a tiempo");
            Thread.sleep(50);
        }
    }

    /** Una réplica que se queda sin Valkey: su permiso deja de renovarse, pero su conexión sigue abierta. */
    private static Connection aislada(ControlCuposValkey c, String empresa, String permiso, String usuario) throws SQLException {
        assertTrue(c.adquirir(empresa, "aislada", permiso));
        c.abriendo(empresa, "aislada", permiso, SesionBd.de(usuario, descriptor(empresa, "lectura", pg.getMappedPort(5432))));
        Connection cx = DriverManager.getConnection(url(pg.getMappedPort(5432)), usuario, "app");
        c.abierta(empresa, "aislada", permiso);
        return cx;
    }

    @Test
    void el_lugar_sigue_ocupado_hasta_que_la_sesion_se_cierra() throws Exception {
        var c = control(jedis, 1, CORTA);
        try (Connection cx = aislada(c, "e", "p", "u1")) {
            assertEquals("o\u001fu1\u001fe\u001fprincipal\u001flectura\u001fPOSTGRESQL://127.0.0.1:" + pg.getMappedPort(5432)
                    + "/postgres\u001faislada", jedis.hget("go:e:cupo:sesiones", "p"), "mismo formato que .NET");
            Thread.sleep(2300); // más que la vigencia y que lo que antes duraba la clave
            assertFalse(c.adquirir("e", "otra", "q"));
            assertEquals(new ConciliadorCupos.Resultado(0, 1), conciliador().conciliar());
            assertFalse(c.adquirir("e", "otra", "q"));
            assertTrue(cx.isValid(2), "conciliar no corta a nadie");
        }
        esperar(() -> abiertas("u1") == 0);
        assertEquals(new ConciliadorCupos.Resultado(1, 0), conciliador().conciliar());
        assertTrue(c.adquirir("e", "otra", "q"));
        assertEquals(new ConciliadorCupos.Resultado(0, 0), conciliador().conciliar());
    }

    @Test
    void si_la_replica_reaparece_recupera_su_lugar() throws Exception {
        var c = control(jedis, 1, CORTA);
        try (Connection cx = aislada(c, "e", "p", "u1")) {
            Thread.sleep(1200);
            assertFalse(c.adquirir("e", "otra", "q"));
            c.renovar("e", "aislada", List.of("p"));
            assertEquals(1, c.enUso("e"), "no se cuenta dos veces");
            assertEquals(new ConciliadorCupos.Resultado(0, 0), conciliador().conciliar());
        }
        c.liberar("e", "aislada", "p");
        Thread.sleep(300);
        assertEquals(0, c.enUso("e"));
        assertFalse(jedis.exists("go:e:cupo:sesiones"));
    }

    @Test
    void con_un_usuario_compartido_libera_solo_las_que_sobran() throws Exception {
        var c = control(jedis, 3, CORTA);
        var opciones = new OpcionesCupo(c, Duration.ofMillis(500));
        try (var viva = replica(jedis, pg.getMappedPort(5432), "app", opciones); Connection a = abrir(viva, "e")) {
            Connection cerrada = aislada(c, "e", "p1", "app");
            try (Connection abierta = aislada(c, "e", "p2", "app")) {
                cerrada.close();
                Thread.sleep(1500);
                esperar(() -> abiertas("app") == 2);
                assertEquals(new ConciliadorCupos.Resultado(1, 1), conciliador().conciliar());
                assertEquals(2, c.enUso("e"), "tantos lugares como sesiones");
            }
            esperar(() -> abiertas("app") == 1);
            assertEquals(new ConciliadorCupos.Resultado(1, 0), conciliador().conciliar());
            assertTrue(a.isValid(2));
        }
    }

    @Test
    void lo_que_no_se_puede_comprobar_sigue_contando() throws Exception {
        var c = control(jedis, 2, CORTA);
        aislada(c, "e", "p", "u1").close();
        Thread.sleep(1200);
        var otraBase = new ConciliadorCupos(c, (e, r) -> Optional.of(descriptor(e, r, 1)),
                new TerminadorSesionesJdbc(d -> { throw new AssertionError("no debe conectarse a lo que diga Valkey"); }));
        assertEquals(new ConciliadorCupos.Resultado(0, 1), otraBase.conciliar());
        assertEquals(1, otraBase.liberarSinComprobar("e", Fuentes.PRINCIPAL, "ops", "la base se dio de baja"));
        assertEquals(0, c.enUso("e"));
    }

    @Test
    void si_se_detuvo_al_abrir_espera_otra_pasada() throws Exception {
        var c = control(jedis, 1, CORTA);
        assertTrue(c.adquirir("e", "x", "p"));
        c.abriendo("e", "x", "p", SesionBd.de("u1", descriptor("e", "lectura", pg.getMappedPort(5432))));
        Thread.sleep(1200);
        var conciliador = conciliador();
        assertEquals(new ConciliadorCupos.Resultado(0, 1), conciliador.conciliar());
        assertEquals(new ConciliadorCupos.Resultado(1, 0), conciliador.conciliar());
    }

    /** Anota una sesión ya abierta sin abrirla en PostgreSQL: para el conciliador, está cerrada. */
    private static void anotadaAbierta(ControlCuposValkey c, String participante, String permiso, String usuario) {
        assertTrue(c.adquirir("e", participante, permiso));
        c.abriendo("e", participante, permiso, SesionBd.de(usuario, descriptor("e", "lectura", pg.getMappedPort(5432))));
        assertTrue(c.abierta("e", participante, permiso));
    }

    // P0-02: al comprobar que ya no están las sesiones de un participante que dejó de renovar, el conciliador lo releva
    // en el mismo paso en que devuelve sus lugares. Si reaparece, no vuelve a ocuparlos.
    @Test
    void P0_02_releva_al_participante_que_dejo_de_renovar_y_no_resucita_sus_permisos() throws Exception {
        var zombi = control(jedis, 2, CORTA);
        aislada(zombi, "e", "p", "u1").close(); // su sesión ya no está en PostgreSQL
        Thread.sleep(1200); // deja de renovar: su permiso vence y queda incierto
        esperar(() -> abiertas("u1") == 0);
        assertEquals(new ConciliadorCupos.Resultado(1, 0), conciliador().conciliar());

        zombi.renovar("e", "aislada", List.of("p"));
        assertEquals(0, zombi.enUso("e"), "su permiso viejo no resucita al renovar");
        zombi.dudoso("e", "aislada", "p");
        assertEquals(0, zombi.enUso("e"), "ni al declararlo dudoso");
        assertFalse(zombi.adquirir("e", "aislada", "p2"), "no toma lugares");
        assertThrows(IllegalStateException.class, () -> zombi.abriendo("e", "aislada", "p2",
                SesionBd.de("u1", descriptor("e", "lectura", pg.getMappedPort(5432)))), "no abre");
        assertTrue(zombi.adquirir("e", "otra", "q1"), "los demás participantes siguen tomando");
        assertTrue(zombi.adquirir("e", "otra", "q2"), "el zombi no ocupa ninguno de los dos lugares");
    }

    // P0-02: nunca se releva a un participante vivo, ni al que renueva ni al que quedó ocioso tras una conexión dudosa.
    @Test
    void P0_02_no_releva_a_los_participantes_vivos_del_mismo_ambito() throws Exception {
        var c = control(jedis, 3, CORTA);
        assertTrue(c.adquirir("e", "viva", "v"));
        anotadaAbierta(c, "viva", "v2", "u1");
        c.dudoso("e", "viva", "v2"); // su cierre falló: el lugar queda incierto
        anotadaAbierta(c, "ociosa", "o", "u2");
        c.dudoso("e", "ociosa", "o"); // su única conexión; no le quedan permisos que renovar
        for (int i = 0; i < 6; i++) {
            Thread.sleep(250);
            c.renovar("e", "viva", List.of("v"));
        }
        assertEquals(new ConciliadorCupos.Resultado(2, 0), conciliador().conciliar());
        assertTrue(c.adquirir("e", "viva", "v3"), "la que renueva no fue relevada");
        assertTrue(c.adquirir("e", "ociosa", "o2"), "la ociosa tampoco: nunca dejó de renovar un permiso");
    }

    // P0-02: una instancia nueva del participante relevado (generación posterior) sigue operando.
    @Test
    void P0_02_una_instancia_nueva_del_participante_relevado_sigue_operando() throws Exception {
        var zombi = control(jedis, 2, CORTA);
        anotadaAbierta(zombi, "aislada", "p", "u1");
        Thread.sleep(1200);
        assertEquals(new ConciliadorCupos.Resultado(1, 0), conciliador().conciliar());
        assertFalse(zombi.adquirir("e", "aislada", "p2"), "la instancia vieja quedó relevada");

        var nueva = control(jedis, 2, CORTA);
        assertTrue(nueva.adquirir("e", "aislada", "n"));
        nueva.abriendo("e", "aislada", "n", SesionBd.de("u1", descriptor("e", "lectura", pg.getMappedPort(5432))));
        assertTrue(nueva.abierta("e", "aislada", "n"));
        nueva.renovar("e", "aislada", List.of("n"));
        assertEquals(1, nueva.enUso("e"));
        assertEquals(new ConciliadorCupos.Resultado(0, 0), conciliador().conciliar());
    }

    // P0-02: una anotación de una versión anterior, sin participante, se concilia igual y no releva a nadie.
    @Test
    void P0_02_una_anotacion_sin_participante_se_concilia_sin_relevar() {
        jedis.hset("go:e:cupo:sesiones", "viejo", "o\u001fu1\u001fe\u001fprincipal\u001flectura\u001fPOSTGRESQL://127.0.0.1:"
                + pg.getMappedPort(5432) + "/postgres");
        jedis.zadd("go:e:cupo", Double.POSITIVE_INFINITY, "r:viejo");
        jedis.sadd("go:cupos", "e");
        var c = control(jedis, 1, CORTA);
        assertEquals("", c.anotadas("e").get(0).participante());
        assertEquals(new ConciliadorCupos.Resultado(1, 0), conciliador().conciliar());
        assertEquals(0, c.enUso("e"));
    }

    @Test
    void una_sesion_de_un_usuario_borrado_se_cuenta() throws Exception {
        sql("create role temporal login password 'app'");
        var t = new TerminadorSesionesJdbc(d -> DriverManager.getConnection(url(d.puerto()), "postgres", "postgres"));
        Descriptor d = descriptor("e", "lectura", pg.getMappedPort(5432));
        try (Connection cx = DriverManager.getConnection(url(d.puerto()), "temporal", "app")) {
            sql("drop role temporal");
            assertEquals(0, t.contar(d, "temporal"), "PostgreSQL ya no sabe de quién es");
            assertEquals(1, t.contarPosibles(d, "temporal"));
            assertEquals(0, t.contarPosibles(d, "u2"), "a un usuario que existe no se le suma");
        }
    }

    /** Réplica en otro proceso: abre una conexión, la deja en una consulta larga y avisa. */
    public static final class Proceso {
        public static void main(String[] a) throws Exception {
            var j = new JedisPooled("127.0.0.1", Integer.parseInt(a[1]));
            var f = replica(j, Integer.parseInt(a[0]), "u2", new OpcionesCupo(control(j, 1, CORTA), Duration.ofSeconds(5)));
            try (Statement s = abrir(f, "muerta").createStatement()) {
                System.out.println("LISTA");
                s.execute("select pg_sleep(5)");
            }
        }
    }

    @Test
    void tras_matar_el_proceso_no_se_libera_mientras_la_base_siga_trabajando() throws Exception {
        String cp = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        ProcessBuilder pb = new ProcessBuilder(System.getProperty("java.home") + "/bin/java", Proceso.class.getName(),
                "" + pg.getMappedPort(5432), "" + valkey.getMappedPort(6379)).redirectError(ProcessBuilder.Redirect.DISCARD);
        pb.environment().put("CLASSPATH", cp); // en la línea de comandos no cabe
        Process p = pb.start();
        try (var r = p.inputReader()) {
            String linea;
            while ((linea = r.readLine()) != null && !linea.equals("LISTA")) {
                // otras líneas de los drivers
            }
            assertEquals("LISTA", linea);
            esperar(() -> {
                try (Statement s = admin.createStatement(); var q = s.executeQuery(
                        "select 1 from pg_stat_activity where usename = 'u2' and state = 'active' and query like '%pg_sleep%'")) {
                    return q.next();
                }
            });
        } finally {
            p.destroyForcibly().waitFor();
        }
        var c = control(jedis, 1, CORTA);
        Thread.sleep(1500);
        assertEquals(1, abiertas("u2"), "PostgreSQL no nota la caída hasta terminar la consulta");
        assertFalse(c.adquirir("muerta", "nueva", "n"), "antes se habría liberado al vencer");
        assertEquals(new ConciliadorCupos.Resultado(0, 1), conciliador().conciliar());
        esperar(() -> abiertas("u2") == 0);
        assertEquals(new ConciliadorCupos.Resultado(1, 0), conciliador().conciliar());
        assertTrue(c.adquirir("muerta", "nueva", "n"));
    }

    @Test
    void el_limite_por_servidor_suma_a_todas_las_empresas() throws Exception {
        int puerto = pg.getMappedPort(5432);
        Map<String, AtomicInteger> atendidas = Map.of("a", new AtomicInteger(), "b", new AtomicInteger(), "c", new AtomicInteger());
        List<FuenteDatosMultiTenantHikari> replicas = new ArrayList<>();
        List<Thread> hilos = new ArrayList<>();
        var fin = new AtomicBoolean();
        var fallo = new AtomicReference<Throwable>();
        int maximo = 0;
        try {
            for (String empresa : atendidas.keySet()) {
                // Cada base admite 4 y son tres: sin el límite del servidor llegarían a 12.
                var f = replica(jedis, puerto, "app", new OpcionesCupo(control(jedis, 4, CORTA), Duration.ofSeconds(10))
                        .conLimitePorServidor(control(jedis, 5, CORTA)));
                replicas.add(f);
                for (int i = 0; i < 4; i++) {
                    Thread t = new Thread(() -> {
                        while (!fin.get()) {
                            try (Connection cx = abrir(f, empresa); Statement s = cx.createStatement()) {
                                s.execute("select pg_sleep(0.01)");
                                atendidas.get(empresa).incrementAndGet();
                            } catch (SQLException | RuntimeException e) {
                                fallo.compareAndSet(null, e);
                            }
                        }
                    });
                    t.start();
                    hilos.add(t);
                }
            }
            long hasta = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (System.nanoTime() < hasta) {
                maximo = Math.max(maximo, abiertas("app"));
                Thread.sleep(5);
            }
        } finally {
            fin.set(true);
            for (Thread t : hilos) t.join();
            replicas.forEach(FuenteDatosMultiTenantHikari::close);
        }
        assertNull(fallo.get(), () -> "" + fallo.get());
        assertTrue(maximo >= 4 && maximo <= 5, "abiertas en el servidor: " + maximo);
        atendidas.forEach((e, n) -> assertTrue(n.get() > 20, "todas las empresas atienden: " + atendidas));
        System.out.println("[GO-CUPO] servidor con límite 5 y tres empresas: máximo " + maximo + ", atendidas " + atendidas);
        Thread.sleep(300);
        assertEquals(0, control(jedis, 5, CORTA).enUso(Fuentes.ambitoServidor("POSTGRESQL", "127.0.0.1", puerto)));
        for (String empresa : atendidas.keySet()) {
            assertEquals(0, control(jedis, 5, CORTA).enUso(empresa));
        }
    }

    @Test
    void lleno_el_servidor_lo_dice_y_no_gasta_lugares_de_la_base() {
        int puerto = pg.getMappedPort(5432);
        var base = control(jedis, 4, CORTA);
        String servidor = Fuentes.ambitoServidor("POSTGRESQL", "127.0.0.1", puerto);
        assertTrue(control(jedis, 1, Duration.ofSeconds(15)).adquirir(servidor, "otro", "z"));
        try (var f = replica(jedis, puerto, "app", new OpcionesCupo(base, Duration.ofMillis(500))
                .conLimitePorServidor(control(jedis, 1, CORTA)))) {
            var e = assertThrows(CupoAgotadoException.class, () -> abrir(f, "e"));
            assertTrue(e.getMessage().contains("servidor 127.0.0.1:" + puerto), e.getMessage());
            assertEquals(0, base.enUso("e"));
        }
    }
}
