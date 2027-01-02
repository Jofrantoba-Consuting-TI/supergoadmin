package com.jofrantoba.go.adaptador.runtime;

import com.jofrantoba.go.adaptador.cupo.ConciliadorCupos;
import com.jofrantoba.go.adaptador.cupo.ControlCuposValkey;
import com.jofrantoba.go.adaptador.cupo.OpcionesCupo;
import com.jofrantoba.go.adaptador.jdbc.FuenteDatosMultiTenantHikari;
import com.jofrantoba.go.adaptador.rotacion.OpcionesRotacion;
import com.jofrantoba.go.adaptador.rotacion.TerminadorSesionesJdbc;
import com.jofrantoba.go.adaptador.transporte.ModoTransporte;
import com.jofrantoba.go.adaptador.valkey.RegistroGeneracionValkey;
import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.ProveedorCredencial;
import com.jofrantoba.go.contracts.puerto.RepositorioDescriptor;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
import com.jofrantoba.go.cp.proceso.ResultadoRotacion;
import com.jofrantoba.go.cp.proceso.RotarCredenciales;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.lifecycle.Startables;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.params.ScanParams;
import redis.clients.jedis.resps.ScanResult;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Certificación P0-04 en PostgreSQL: rotación de credenciales <b>propias del runtime</b> bajo carga. Un pool con cupo
 * sigue atendiendo mientras rota por generaciones, y durante la rotación conviven dos generaciones. El drenaje ocurre
 * dentro del cupo y ninguna transacción se corta. La clave en claro no aparece en lo observable:
 * <ul>
 *   <li>los logs del motor, con {@code log_statement=all};</li>
 *   <li>los logs y la salida de la aplicación;</li>
 *   <li>Valkey, donde está el estado del plano de control (cupo, generaciones, credenciales en uso);</li>
 *   <li>el verificador que guarda el motor, que es SCRAM-SHA-256 y no contiene la clave.</li>
 * </ul>
 * OpenBao no participa: el perfil <i>runtime-owned</i> no lo usa.
 *
 * <p>Se activa con {@code GO_CERT_ROTACION_CARGA=1}; CI no la corre. {@code GO_CERT_ROTACION_CARGA_ROTACIONES} fija
 * cuántas rotaciones hace (3 por defecto; 1 para un ensayo corto). Paridad con RotacionRuntimeCargaE2E de .NET.
 */
class RotacionRuntimeCargaTest {

    private static final String EMPRESA = "empresa-rt";
    private static final int LIMITE = 6;
    private static final int HILOS = 12;
    private static GenericContainer<?> pg;
    private static GenericContainer<?> valkey;
    private static JedisPooled jedis;
    private static PGSimpleDataSource admin;

    /** Una credencial emitida: la clave se guarda solo para buscarla después en lo observable. */
    private record Emitida(String usuario, String clave, long cuando) {
    }

    @BeforeAll
    static void arriba() throws Exception {
        assumeTrue("1".equals(System.getenv("GO_CERT_ROTACION_CARGA")), "activar con GO_CERT_ROTACION_CARGA=1");
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        pg = new GenericContainer<>("postgres:16-alpine").withEnv("POSTGRES_PASSWORD", "postgres").withExposedPorts(5432)
                .withCommand("postgres", "-c", "log_statement=all", "-c", "log_connections=on")
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));
        valkey = new GenericContainer<>("valkey/valkey:8.1-alpine").withExposedPorts(6379);
        Startables.deepStart(pg, valkey).join();
        jedis = new JedisPooled(valkey.getHost(), valkey.getMappedPort(6379));
        admin = new PGSimpleDataSource();
        admin.setUrl("jdbc:postgresql://" + pg.getHost() + ":" + pg.getMappedPort(5432) + "/postgres");
        admin.setUser("postgres");
        admin.setPassword("postgres");
        try (Connection c = admin.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE ROLE rol_app_lectura NOLOGIN");
            s.execute("CREATE TABLE carga (id bigserial PRIMARY KEY, hilo int NOT NULL, n int NOT NULL)");
            s.execute("GRANT SELECT, INSERT ON carga TO rol_app_lectura");
            s.execute("GRANT USAGE ON SEQUENCE carga_id_seq TO rol_app_lectura");
        }
    }

    @AfterAll
    static void abajo() {
        if (jedis != null) jedis.close();
        if (valkey != null) valkey.stop();
        if (pg != null) pg.stop();
    }

    private static Descriptor descriptor() {
        return new Descriptor("d", EMPRESA, "lectura", "POSTGRESQL", pg.getHost(), pg.getMappedPort(5432), "postgres",
                "SET_ROLE", "rol_app_lectura");
    }

    private static Concesion concesion() {
        return new Concesion("c", EMPRESA, "lectura", "ana@" + EMPRESA, Instant.now(), Instant.now().plusSeconds(3600));
    }

    private static int rotaciones() {
        String v = System.getenv("GO_CERT_ROTACION_CARGA_ROTACIONES");
        return v == null || v.isBlank() ? 3 : Integer.parseInt(v.trim());
    }

    // P0-04: rota credenciales runtime-owned bajo carga, dentro del cupo, sin cortar transacciones ni exponer la clave.
    @Test
    void P0_04_rota_credenciales_propias_del_runtime_bajo_carga_dentro_del_cupo_y_sin_exponer_la_clave() throws Exception {
        Queue<Emitida> emitidas = new ConcurrentLinkedQueue<>();
        Queue<String> problemas = new ConcurrentLinkedQueue<>();
        StringBuffer logApp = new StringBuffer();
        Handler captura = capturarLogs(logApp);
        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream salida = new ByteArrayOutputStream();
        System.setOut(new PrintStream(new Copia(out, salida), true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(new Copia(err, salida), true, StandardCharsets.UTF_8));

        RepositorioDescriptor repo = (e, r) -> Optional.of(descriptor());
        var registro = new RegistroGeneracionValkey(jedis, "go:");
        var revocador = new RevocadorCredencialRuntimePostgres(admin);
        var control = new ControlCuposValkey(jedis, LIMITE, "go:", Duration.ofSeconds(3)).reteniendoInciertos();
        control.declararLibroNuevo();
        var terminador = new TerminadorSesionesJdbc(d -> admin.getConnection());
        var rotacion = new RotarCredenciales(registro, repo, revocador, terminador, null, Duration.ofSeconds(30));
        ProveedorCredencial real = new ProveedorCredencialRuntimePostgres(admin, Duration.ofMinutes(15), 2);
        ProveedorCredencial proveedor = d -> {
            CredencialEfimera c = real.obtener(d);
            Emitida e = new Emitida(c.usuario(), new String(c.secreto()), System.nanoTime());
            emitidas.add(e);
            revisarVerificador(e, problemas);
            return c;
        };

        AtomicBoolean seguir = new AtomicBoolean(true);
        AtomicInteger ok = new AtomicInteger();
        Queue<String> errores = new ConcurrentLinkedQueue<>();
        AtomicInteger maximo = new AtomicInteger();
        AtomicInteger convivencias = new AtomicInteger();
        var rotando = new AtomicReference<Set<String>>(); // generación anterior, mientras rota
        var desde = new AtomicLong(Long.MAX_VALUE);
        List<Thread> hilos = new ArrayList<>();
        List<ResultadoRotacion> actas = new ArrayList<>();
        try (var fuente = new FuenteDatosMultiTenantHikari(repo, proveedor, new PropagadorIdentidadPostgres(), LIMITE,
                ModoTransporte.PLANO, null, new OpcionesRotacion(registro, revocador, "replica-rt", Duration.ofMillis(200), null),
                new OpcionesCupo(control, Duration.ofSeconds(10)));
             AutoCloseable conciliador = new ConciliadorCupos(control, repo, terminador).programar(Duration.ofSeconds(1))) {
            try {
                for (int i = 0; i < HILOS; i++) {
                    int hilo = i;
                    hilos.add(Thread.ofPlatform().name("carga-" + i).start(() -> {
                        int n = 0;
                        while (seguir.get()) {
                            try (Connection c = fuente.getConnection(concesion())) {
                                transaccion(c, hilo, n++);
                                ok.incrementAndGet();
                            } catch (Exception e) {
                                errores.add(e + " / " + e.getCause());
                            }
                        }
                    }));
                }
                hilos.add(Thread.ofPlatform().name("muestreo").start(() -> {
                    while (seguir.get()) {
                        try {
                            List<String> activos = activos();
                            maximo.accumulateAndGet(activos.size(), Math::max);
                            Set<String> anteriores = rotando.get();
                            if (anteriores != null) {
                                Set<String> nuevos = emitidasDesde(emitidas, desde.get());
                                if (activos.stream().anyMatch(anteriores::contains) && activos.stream().anyMatch(nuevos::contains)) {
                                    convivencias.incrementAndGet();
                                }
                            }
                            Thread.sleep(10);
                        } catch (Exception e) {
                            problemas.add("muestreo: " + e);
                        }
                    }
                }));
                Thread.sleep(2000);
                for (int i = 0; i < rotaciones(); i++) {
                    Set<String> antes = new HashSet<>(activos());
                    antes.addAll(emitidas.stream().map(Emitida::usuario).toList());
                    int previo = ok.get();
                    desde.set(System.nanoTime());
                    rotando.set(antes);
                    ResultadoRotacion r = rotacion.rotar(EMPRESA, "lectura");
                    Thread.sleep(300);
                    rotando.set(null);
                    actas.add(r);
                    assertTrue(r.completa(), r.toString());
                    assertTrue(r.previas() > 0, "había conexiones que rotar: " + r);
                    assertEquals(0, r.forzadas(), "el drenaje no cortó nada: " + r);
                    assertEquals(0, sesiones(antes), "sesiones de la generación anterior tras rotar");
                    assertEquals(0, rolesExistentes(antes), "roles de la generación anterior tras rotar");
                    assertTrue(ok.get() > previo, "la carga siguió durante la rotación");
                    Thread.sleep(1500);
                }
            } finally { // la carga se detiene antes de cerrar la fuente: cerrarla no es cortar transacciones
                seguir.set(false);
                for (Thread t : hilos) {
                    t.join(30_000);
                }
            }
        } finally {
            seguir.set(false);
            Logger.getLogger("").removeHandler(captura);
            System.setOut(out);
            System.setErr(err);
        }

        int filas = contarFilas();
        String logMotor = pg.getLogs();
        String estadoValkey = volcarValkey();
        String logAplicacion = logApp + salida.toString(StandardCharsets.UTF_8);
        List<String> claves = emitidas.stream().map(Emitida::clave).toList();
        long enLogMotor = claves.stream().filter(logMotor::contains).count();
        long enLogApp = claves.stream().filter(logAplicacion::contains).count();
        long enValkey = claves.stream().filter(estadoValkey::contains).count();
        boolean pasa = errores.isEmpty() && problemas.isEmpty() && filas == ok.get() && maximo.get() <= LIMITE
                && convivencias.get() > 0 && enLogMotor == 0 && enLogApp == 0 && enValkey == 0;
        System.out.println("[GO-ROTACION-RT] PostgreSQL · rotaciones " + actas.size() + " · transacciones " + ok.get()
                + " (filas " + filas + ") · errores " + errores.size() + " · máximo en la BD " + maximo.get() + "/" + LIMITE
                + " · muestras con dos generaciones " + convivencias.get() + " · credenciales emitidas " + claves.size()
                + " · claves en log del motor/app/Valkey " + enLogMotor + "/" + enLogApp + "/" + enValkey);
        System.out.println("RESULTADO " + (pasa ? "PASS" : "FAIL") + " rotacion-carga-runtime postgresql (java)");

        assertEquals(List.of(), errores.stream().limit(5).toList(), "ninguna transacción se cortó (" + errores.size() + ")");
        assertEquals(List.of(), List.copyOf(problemas));
        assertEquals(ok.get(), filas, "cada transacción confirmada quedó escrita");
        assertTrue(maximo.get() <= LIMITE, "sesiones en la BD: " + maximo.get() + " con cupo " + LIMITE);
        assertTrue(convivencias.get() > 0, "conviven dos generaciones durante la rotación");
        assertTrue(logMotor.contains("CREATE ROLE") && logMotor.contains("SCRAM-SHA-256$"),
                "el log del motor registra las sentencias: la búsqueda no es en vano");
        assertEquals(0, enLogMotor, "claves en claro en el log del motor");
        assertEquals(0, enLogApp, "claves en claro en los logs de la aplicación");
        assertEquals(0, enValkey, "claves en claro en Valkey (plano de control)");
        assertFalse(claves.isEmpty());
    }

    private static void transaccion(Connection c, int hilo, int n) throws SQLException {
        c.setAutoCommit(false);
        try (PreparedStatement ps = c.prepareStatement("INSERT INTO carga (hilo, n) VALUES (?, ?)");
             Statement s = c.createStatement()) {
            ps.setInt(1, hilo);
            ps.setInt(2, n);
            ps.executeUpdate();
            s.execute("SELECT pg_sleep(0.2)"); // transacción larga: durante la rotación hay préstamos de la anterior
            c.commit();
        } catch (SQLException e) {
            c.rollback();
            throw e;
        }
    }

    /** El motor guarda el verificador SCRAM y nunca la clave (P0-04). */
    private static void revisarVerificador(Emitida e, Queue<String> problemas) {
        try (Connection c = admin.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT rolpassword FROM pg_authid WHERE rolname = ?")) {
            ps.setString(1, e.usuario());
            try (ResultSet r = ps.executeQuery()) {
                String v = r.next() ? r.getString(1) : null;
                if (v == null || !v.startsWith("SCRAM-SHA-256$") || v.contains(e.clave())) {
                    problemas.add("verificador inesperado para " + e.usuario());
                }
            }
        } catch (SQLException x) {
            problemas.add("no se pudo leer el verificador de " + e.usuario() + ": " + x.getMessage());
        }
    }

    private static Set<String> emitidasDesde(Queue<Emitida> emitidas, long desde) {
        Set<String> r = new HashSet<>();
        for (Emitida e : emitidas) {
            if (e.cuando() >= desde) {
                r.add(e.usuario());
            }
        }
        return r;
    }

    private static List<String> activos() throws SQLException {
        List<String> r = new ArrayList<>();
        try (Connection c = admin.getConnection(); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT usename FROM pg_stat_activity WHERE usename LIKE 'go\\_rt\\_%'")) {
            while (rs.next()) {
                r.add(rs.getString(1));
            }
        }
        return r;
    }

    private static int sesiones(Set<String> usuarios) throws SQLException {
        return contar("SELECT count(*) FROM pg_stat_activity WHERE usename = ANY (?)", usuarios);
    }

    private static int rolesExistentes(Set<String> usuarios) throws SQLException {
        return contar("SELECT count(*) FROM pg_roles WHERE rolname = ANY (?)", usuarios);
    }

    private static int contar(String sql, Set<String> usuarios) throws SQLException {
        try (Connection c = admin.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setArray(1, c.createArrayOf("text", usuarios.toArray()));
            try (ResultSet r = ps.executeQuery()) {
                r.next();
                return r.getInt(1);
            }
        }
    }

    private static int contarFilas() throws SQLException {
        try (Connection c = admin.getConnection(); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT count(*) FROM carga")) {
            r.next();
            return r.getInt(1);
        }
    }

    /** Todo lo que hay en Valkey, como texto: cupo, sesiones anotadas, generaciones y credenciales en uso. */
    private static String volcarValkey() {
        StringBuilder b = new StringBuilder();
        String cursor = ScanParams.SCAN_POINTER_START;
        do {
            ScanResult<String> r = jedis.scan(cursor);
            for (String k : r.getResult()) {
                b.append(k).append('\n');
                switch (jedis.type(k)) {
                    case "string" -> b.append(jedis.get(k));
                    case "hash" -> b.append(jedis.hgetAll(k));
                    case "zset" -> b.append(jedis.zrange(k, 0, -1));
                    case "set" -> b.append(jedis.smembers(k));
                    case "list" -> b.append(jedis.lrange(k, 0, -1));
                    default -> b.append("?");
                }
                b.append('\n');
            }
            cursor = r.getCursor();
        } while (!cursor.equals(ScanParams.SCAN_POINTER_START));
        return b.toString();
    }

    private static Handler capturarLogs(StringBuffer destino) {
        Handler h = new Handler() {
            private final SimpleFormatter formato = new SimpleFormatter();

            @Override
            public void publish(LogRecord r) {
                destino.append(formato.format(r));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        h.setLevel(java.util.logging.Level.ALL);
        Logger.getLogger("").addHandler(h);
        return h;
    }

    /** Escribe en la salida original y, además, en la copia que se revisa al final. */
    private static final class Copia extends OutputStream {
        private final OutputStream original;
        private final ByteArrayOutputStream copia;

        Copia(OutputStream original, ByteArrayOutputStream copia) {
            this.original = original;
            this.copia = copia;
        }

        @Override
        public void write(int b) throws IOException {
            original.write(b);
            synchronized (copia) {
                copia.write(b);
            }
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            original.write(b, off, len);
            synchronized (copia) {
                copia.write(b, off, len);
            }
        }
    }
}
