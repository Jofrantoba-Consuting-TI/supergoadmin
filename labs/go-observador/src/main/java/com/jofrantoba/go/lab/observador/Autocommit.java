package com.jofrantoba.go.lab.observador;

import com.jofrantoba.go.lab.observador.CapturaGo.Modo;
import com.jofrantoba.go.lab.observador.ConexionGo.Auto;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/** Atribucion con autocommit: casos contra la BD y costo en el hilo de la aplicacion. */
public final class Autocommit {
    static final int FORMAS = 9;
    private static final String INSERTA = "insert into tmov01(tipo,ncre,ncuo,imp,mon,ref) values ('01',?,1,1,'PEN',?)";
    private static int malas;

    public static void main(String[] a) throws Exception {
        if (a[0].equals("casos")) {
            casos(a[1]);
            System.exit(malas == 0 ? 0 : 1);
        }
        latencia(a[1]);
    }

    /** Una operacion con autocommit, en cada forma habitual de escribir por JDBC. Devuelve lo que ve la aplicacion. */
    static String operacion(Connection c, int forma, int cuenta, String ref) throws SQLException {
        String literal = "insert into tmov01(tipo,ncre,ncuo,imp,mon,ref) values ('01'," + cuenta + ",1,1,'PEN','" + ref + "')";
        switch (forma) {
            case 0:
                try (PreparedStatement p = preparar(c, INSERTA, cuenta, ref)) {
                    return "n=" + p.executeUpdate(); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- SQL fijo de la prueba
                }
            case 1:
                try (Statement s = c.createStatement()) {
                    return "rs=" + s.execute(literal + " -- comentario final") + " n=" + s.getUpdateCount() + " mas=" + s.getMoreResults() + " fin=" + s.getUpdateCount(); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- SQL fijo de la prueba
                }
            case 2:
                try (PreparedStatement p = c.prepareStatement(INSERTA, new String[] {"id", "ref"})) {
                    p.setInt(1, cuenta);
                    p.setString(2, ref);
                    int n = p.executeUpdate();
                    try (ResultSet k = p.getGeneratedKeys()) {
                        return "n=" + n + " clave=" + k.next() + " " + (k.getLong(1) > 0) + " " + k.getString(2).equals(ref) + " " + k.next();
                    }
                }
            case 3:
                try (PreparedStatement p = preparar(c, INSERTA + " returning ref", cuenta, ref); ResultSet r = p.executeQuery()) {
                    return "fila=" + r.next() + " " + r.getString(1).equals(ref) + " " + r.next();
                }
            case 4:
                try (PreparedStatement p = preparar(c, INSERTA, cuenta, ref)) {
                    for (int i = 0; i < 3; i++) {
                        p.addBatch();
                    }
                    return "lote=" + Arrays.toString(p.executeBatch()); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- SQL fijo de la prueba
                }
            case 5:
                try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("/* a */ with x as (" + literal + " returning ref) select count(*) from x")) { // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- SQL fijo de la prueba
                    return "cte=" + r.next() + " " + r.getInt(1);
                }
            case 6: // falla y no deja nada; la conexion sigue util
                String e = "sin error";
                try (Statement s = c.createStatement()) {
                    s.executeUpdate(literal.replace(",1,1,", ",1,1/0,")); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- SQL fijo de la prueba
                } catch (SQLException x) {
                    e = x.getSQLState();
                }
                try (Statement s = c.createStatement()) {
                    return "error=" + e + " n=" + s.executeUpdate(literal); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- SQL fijo de la prueba
                }
            case 7: // transaccion escrita en SQL, primero deshecha y luego confirmada
                try (Statement s = c.createStatement()) {
                    s.execute("begin");
                    s.executeUpdate(literal); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- SQL fijo de la prueba
                    s.execute("rollback");
                    s.execute("begin");
                    int n = s.executeUpdate(literal) + s.executeUpdate(literal); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- SQL fijo de la prueba
                    s.execute("commit");
                    return "n=" + n;
                }
            default: // la misma sentencia preparada, varias veces
                int n = 0;
                try (PreparedStatement p = preparar(c, INSERTA, cuenta, ref)) {
                    for (int i = 0; i < 7; i++) { // supera el umbral en que el driver la prepara en el servidor
                        n += p.executeUpdate(); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- SQL fijo de la prueba
                    }
                }
                try (PreparedStatement p = c.prepareStatement("update tcta02 set sal = sal - 1 where ncta = ?")) {
                    p.setInt(1, cuenta);
                    return "n=" + n + " u=" + p.executeUpdate();
                }
        }
    }

    private static PreparedStatement preparar(Connection c, String q, int cuenta, String ref) throws SQLException {
        PreparedStatement p = c.prepareStatement(q);
        p.setInt(1, cuenta);
        p.setString(2, ref);
        return p;
    }

    /** La verdad es xmin: el numero que PostgreSQL guarda en cada fila. Se compara con lo que GO anoto. */
    private static void casos(String host) throws Exception {
        String[] nombres = {"preparada", "texto con comentario", "claves generadas", "returning", "lote", "with", "error y reintento", "begin/commit en SQL", "reutilizada"};
        List<Long> xids = new ArrayList<>();
        List<String> sql = new ArrayList<>();
        try (Connection real = DriverManager.getConnection(Comun.jdbc(host), "postgres", ""); // la tabla queda fuera de la publicacion
                Statement s = real.createStatement()) {
            s.execute("create temp table tmov01 (like public.tmov01 including all); create temp table tcta02 as table public.tcta02;"
                    + "create temp table t(id int primary key, v text)");
            s.execute("create procedure pg_temp.graba(r text) language sql as $$ insert into t values (900, r) $$;"
                    + "create procedure pg_temp.parte(r text) language plpgsql as $$ begin insert into t values (901, r); commit; insert into t values (902, r); end $$;"
                    + "create function pg_temp.escribe(r text) returns int language sql as $$ insert into t values (903, r) returning 1 $$");
            for (Auto modo : new Auto[] {Auto.JUNTO, Auto.TRANSACCION}) {
                Connection go = ConexionGo.envolver(real, Modo.JUNTO, modo, false, (x, q) -> { xids.add(x); sql.addAll(q); });
                for (int f = 0; f < FORMAS; f++) {
                    String ref = modo + "|" + f;
                    String sinGo = operacion(real, f, 1, "sin|" + f);
                    xids.clear();
                    sql.clear();
                    String conGo = operacion(go, f, 1, ref);
                    comprobar(modo + " " + nombres[f] + ": misma respuesta que sin GO", sinGo.equals(conGo), sinGo + " / " + conGo);
                    List<Long> filas = numeros(real, "select distinct xmin::text::bigint from tmov01 where ref = '" + ref + "' order by 1");
                    List<Long> dichos = xids.stream().sorted().toList();
                    boolean bien = f == FORMAS - 1 ? dichos.size() == filas.size() + 1 && dichos.containsAll(filas) : dichos.equals(filas); // + el update
                    comprobar(modo + " " + nombres[f] + ": un evento por transaccion, con su numero", bien && !filas.isEmpty(), filas + " / " + dichos);
                    comprobar(modo + " " + nombres[f] + ": sin valores en el evento", sql.stream().noneMatch(q -> q.contains(ref)), sql.toString());
                }
            }
            Connection go = ConexionGo.envolver(real, Modo.JUNTO, Auto.JUNTO, false, (x, q) -> xids.add(x));
            xids.clear();
            try (Statement g = go.createStatement()) {
                g.executeUpdate("update t set v = '' where id = -1");
                g.executeUpdate("insert into t values (1,'a')");
                g.executeUpdate("insert into t values (1,'b') on conflict do nothing");
                g.executeQuery("select 1").close();
                g.execute("vacuum t");
                comprobar("lo que no cambia nada no genera evento; vacuum funciona", xids.size() == 1, xids.toString());
                xids.clear();
                go.setAutoCommit(false);
                g.executeUpdate("insert into t values (2,'c')");
                go.setAutoCommit(true);
                comprobar("activar autocommit confirma lo pendiente y se registra", xids.equals(fila(real, 2)), xids.toString());
                xids.clear();
                g.execute("insert into t values (3,'d'); insert into t values (4,'e')");
                comprobar("varias sentencias en un texto", xids.equals(fila(real, 3)) && xids.equals(fila(real, 4)), xids.toString());
                xids.clear();
                try {
                    g.executeQuery("insert into t values (5,'f')");
                    comprobar("executeQuery sobre un insert falla", false, "no fallo");
                } catch (SQLException e) {
                    comprobar("executeQuery sobre un insert: falla igual que el driver, pero el cambio se registra", e.getSQLState().equals("02000") && xids.equals(fila(real, 5)), e + " " + xids);
                }
                xids.clear();
                PreparedStatement p = go.prepareStatement("insert into t values (?, 'g')");
                go.setAutoCommit(false);
                p.setInt(1, 6);
                p.executeUpdate();
                go.rollback();
                p.setInt(1, 7);
                p.executeUpdate();
                go.commit();
                go.setAutoCommit(true);
                p.setInt(1, 8);
                p.executeUpdate();
                comprobar("preparada que cruza de autocommit a transaccion y vuelve", xids.size() == 2 && xids.contains(fila(real, 7).get(0)) && xids.contains(fila(real, 8).get(0)), xids.toString());
                xids.clear();
                try (PreparedStatement k = go.prepareStatement("insert into t select x, 'k' from generate_series(20, 22) x where x > ?", Statement.RETURN_GENERATED_KEYS)) {
                    k.setInt(1, 20);
                    int n = k.executeUpdate();
                    ResultSet c = k.getGeneratedKeys();
                    comprobar("claves generadas de varias filas", n == 2 && k.getUpdateCount() == 2 && c.next() && c.getInt(1) == 21 && c.next() && !c.next()
                            && xids.equals(fila(real, 21)), n + " " + xids);
                    k.setInt(1, 99);
                    comprobar("claves generadas sin filas", k.executeUpdate() == 0 && !k.getGeneratedKeys().next() && xids.size() == 1, xids.toString());
                }
                xids.clear();
                g.executeUpdate("insert into t values (30, 'k')", Statement.RETURN_GENERATED_KEYS);
                ResultSet kg = g.getGeneratedKeys();
                comprobar("claves generadas con Statement", kg.next() && kg.getInt(1) == 30 && xids.equals(fila(real, 30)), xids.toString());
                xids.clear();
                g.execute("call pg_temp.graba('p')");
                comprobar("procedimiento", xids.equals(fila(real, 900)), xids.toString());
                xids.clear();
                try {
                    g.execute("call pg_temp.parte('p')");
                    limite("procedimiento con commit interno: solo se atribuye su ultimo tramo", xids.equals(fila(real, 902)) && !xids.equals(fila(real, 901)), xids + " " + fila(real, 901) + fila(real, 902));
                } catch (SQLException e) {
                    comprobar("procedimiento con commit interno sigue funcionando", false, e.getMessage());
                }
                xids.clear();
                g.executeQuery("select pg_temp.escribe('p')").close();
                limite("select que escribe por dentro: no se atribuye si las lecturas no se capturan", xids.isEmpty(), xids.toString());
                s.execute("delete from t where id = 903");
                Connection todo = ConexionGo.envolver(real, Modo.JUNTO, Auto.JUNTO, true, (x, q) -> xids.add(x));
                try (Statement h = todo.createStatement()) {
                    h.executeQuery("select pg_temp.escribe('p')").close();
                }
                comprobar("select que escribe por dentro, capturando lecturas", xids.equals(fila(real, 903)), xids.toString());
            }
        }
        System.out.println(malas == 0 ? "CASOS PASS" : "CASOS FAIL (" + malas + ")");
    }

    private static List<Long> fila(Connection c, int id) throws SQLException {
        return numeros(c, "select xmin::text::bigint from t where id = " + id);
    }

    private static List<Long> numeros(Connection c, String q) throws SQLException {
        List<Long> r = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet x = s.executeQuery(q)) {
            while (x.next()) {
                r.add(x.getLong(1));
            }
        }
        return r;
    }

    private static void comprobar(String que, boolean ok, String dato) {
        malas += ok ? 0 : 1;
        System.out.println((ok ? "PASS  " : "FAIL  ") + que + (ok ? "" : " -> " + dato));
    }

    private static void limite(String que, boolean confirmado, String dato) {
        System.out.println((confirmado ? "LIMITE  " : "OTRO    ") + que + " " + dato);
    }

    /** Las variantes se alternan en cada operacion y en la misma conexion: comparten los baches del equipo. */
    private static void latencia(String host) throws Exception {
        try (CapturaGo go = new CapturaGo()) {
            for (int rtt : new int[] {0, 1000}) {
                int puerto = rtt == 0 ? 0 : retardo(host, rtt / 2);
                for (String disco : new String[] {"on", "off"}) {
                    for (boolean lee : disco.equals("on") ? new boolean[] {false} : new boolean[] {false, true}) {
                        medir(go, puerto == 0 ? host + ":5432" : "127.0.0.1:" + puerto, rtt, disco, lee);
                    }
                }
            }
            System.out.println("DATO  eventos descartados=" + go.perdidos());
        }
        System.exit(0);
    }

    private static void medir(CapturaGo go, String donde, int rtt, String disco, boolean lee) throws Exception {
        String[] nombres = lee ? new String[] {"sin GO", "GO en el mismo envio"} : new String[] {"sin GO", "GO en el mismo envio", "GO abre transaccion"};
        int rondas = 5;
        long[][][] t = new long[rondas][nombres.length][];
        for (int r = -1; r < rondas; r++) { // la primera es calentamiento
            List<List<long[]>> partes = new ArrayList<>();
            List<Thread> hs = new ArrayList<>();
            for (int h = 0; h < 4; h++) {
                List<long[]> mio = new ArrayList<>();
                partes.add(mio);
                int cta = 101 + h;
                hs.add(Thread.ofPlatform().start(() -> bucle(go, donde, disco, lee, nombres.length, cta, mio)));
            }
            for (Thread h : hs) {
                h.join();
            }
            for (int v = 0; r >= 0 && v < nombres.length; v++) {
                int k = v;
                t[r][v] = partes.stream().flatMap(List::stream).filter(x -> x[0] == k).mapToLong(x -> x[1]).sorted().toArray();
            }
        }
        for (int v = 0; v < nombres.length; v++) {
            double[] p50 = new double[rondas];
            double[] p99 = new double[rondas];
            double[] d50 = new double[rondas];
            double[] d99 = new double[rondas];
            int n = 0;
            for (int r = 0; r < rondas; r++) {
                p50[r] = pct(t[r][v], .5);
                p99[r] = pct(t[r][v], .99);
                d50[r] = 100 * (p50[r] / pct(t[r][0], .5) - 1);
                d99[r] = 100 * (p99[r] / pct(t[r][0], .99) - 1);
                n += t[r][v].length;
            }
            for (double[] x : new double[][] {p50, p99, d50, d99}) {
                Arrays.sort(x);
            }
            System.out.printf("AUTO red=%.1fms disco=%-3s %-8s %-21s n=%-6d p50=%.3f p99=%.3f ms | extra p50=%+.1f%% [%+.1f a %+.1f]  p99=%+.1f%% [%+.1f a %+.1f]%n", rtt / 1000.0, disco,
                    lee ? "lectura" : "insert", nombres[v], n, p50[2], p99[2], d50[2], d50[0], d50[4], d99[2], d99[0], d99[4]);
        }
    }

    private static void bucle(CapturaGo go, String donde, String disco, boolean lee, int variantes, int cta, List<long[]> t) {
        String url = "jdbc:postgresql://" + donde + "/banco?options=-c%20synchronous_commit=" + disco;
        try (Connection real = DriverManager.getConnection(url, "go_app", "")) {
            long fin = System.nanoTime() + 2_000_000_000L;
            for (int k = cta; System.nanoTime() < fin; k++) {
                int v = k % variantes;
                long ini = System.nanoTime();
                Connection c = v == 0 ? real : go.envolver(real, "latencia", "x", "x", Modo.JUNTO, v == 1 ? Auto.JUNTO : Auto.TRANSACCION, true);
                if (lee) {
                    try (PreparedStatement p = c.prepareStatement("select sal from tcta02 where ncta = ?")) {
                        p.setInt(1, cta);
                        try (ResultSet r = p.executeQuery()) { // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- SQL fijo de la prueba
                            r.next();
                            r.getBigDecimal(1);
                        }
                    }
                } else {
                    try (PreparedStatement p = c.prepareStatement("insert into tvol09(a, relleno) values (?, 'x')")) {
                        p.setInt(1, cta);
                        p.executeUpdate(); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- SQL fijo de la prueba
                    }
                }
                t.add(new long[] {v, System.nanoTime() - ini});
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static double pct(long[] x, double p) {
        return x[(int) (x.length * p)] / 1e6;
    }

    /** Red simulada: retiene cada paquete {@code us} microsegundos por sentido. */
    private static int retardo(String host, int us) throws Exception {
        ServerSocket srv = new ServerSocket(0); // nosemgrep: java.lang.security.audit.crypto.unencrypted-socket.unencrypted-socket -- proxy local del laboratorio
        Thread.ofPlatform().daemon().start(() -> {
            while (true) {
                try {
                    Socket a = srv.accept();
                    Socket b = new Socket(host, 5432); // nosemgrep: java.lang.security.audit.crypto.unencrypted-socket.unencrypted-socket -- proxy local del laboratorio
                    a.setTcpNoDelay(true);
                    b.setTcpNoDelay(true);
                    copiar(a, b, us);
                    copiar(b, a, us);
                } catch (Exception e) {
                    return;
                }
            }
        });
        return srv.getLocalPort();
    }

    private record Trozo(byte[] b, long cuando) { }

    private static void copiar(Socket de, Socket a, int us) {
        LinkedBlockingQueue<Trozo> cola = new LinkedBlockingQueue<>();
        Thread.ofPlatform().daemon().start(() -> {
            try (InputStream in = de.getInputStream()) {
                byte[] b = new byte[65536];
                for (int n; (n = in.read(b)) > 0;) {
                    cola.add(new Trozo(Arrays.copyOf(b, n), System.nanoTime() + us * 1000L));
                }
            } catch (Exception e) {
                // la conexion termino
            }
            cola.add(new Trozo(null, 0));
        });
        Thread.ofPlatform().daemon().start(() -> {
            try (OutputStream out = a.getOutputStream()) {
                for (Trozo t; (t = cola.poll(1, TimeUnit.HOURS)) != null && t.b() != null;) {
                    for (long f; (f = t.cuando() - System.nanoTime()) > 0;) {
                        LockSupport.parkNanos(f);
                    }
                    out.write(t.b());
                    out.flush();
                }
            } catch (Exception e) {
                // la conexion termino
            }
        });
    }

    private Autocommit() { }
}
