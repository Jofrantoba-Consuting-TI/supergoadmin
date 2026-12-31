package com.jofrantoba.go.lab.observador;

import com.jofrantoba.go.lab.observador.CapturaGo.Modo;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/** Simula la aplicacion del banco. La columna {@code ref} lleva el usuario real, para poder verificar. */
public final class Banco {
    public static void main(String[] a) throws Exception {
        if (a[0].equals("latencia")) {
            latencia(a[1]);
        } else {
            carga(Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]), a[0].equals("autocommit"));
        }
    }

    /** Carga mixta contra todas las fuentes durante {@code seg}, con {@code hilos} sesiones por BD y tope de tps por hilo. */
    private static void carga(int seg, int hilos, int tps, boolean suelto) throws Exception {
        AtomicLong ok = new AtomicLong();
        AtomicLong fallos = new AtomicLong();
        long fin = System.nanoTime() + seg * 1_000_000_000L;
        List<Thread> ts = new ArrayList<>();
        try (CapturaGo go = new CapturaGo()) {
            for (String[] f : Comun.fuentes()) {
                for (int h = 0; h < hilos; h++) {
                    int cuenta = h + 1;
                    ts.add(Thread.ofPlatform().start(() -> hilo(go, f[0], f[1], cuenta, fin, tps, suelto, ok, fallos)));
                }
            }
            for (Thread t : ts) {
                t.join();
            }
            Comun.log("CARGA transacciones=" + ok + " fallos=" + fallos + " eventos_go_descartados=" + go.perdidos());
        }
        if (fallos.get() > 0) {
            System.exit(1);
        }
    }

    private static void hilo(CapturaGo go, String fuente, String host, int cuenta, long fin, int tps, boolean suelto, AtomicLong ok, AtomicLong fallos) {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        try (Connection app = DriverManager.getConnection(Comun.jdbc(host), "go_app", "");
                Connection directo = DriverManager.getConnection(Comun.jdbc(host), "go_directo", "")) {
            app.setAutoCommit(false);
            directo.setAutoCommit(false);
            while (System.nanoTime() < fin) {
                long ini = System.nanoTime();
                int azar = r.nextInt(100);
                boolean fuera = azar < 3;
                String usuario = fuera ? "DIRECTO" : "persona-" + r.nextInt(50);
                // La misma conexion fisica pasa de un usuario a otro, como en un pool.
                Connection c = fuera ? directo : go.envolver(app, fuente, usuario, "empresa-" + cuenta % 3, Modo.JUNTO);
                String ref = usuario + "|" + Long.toHexString(r.nextLong());
                if (suelto && r.nextInt(10) < 8) { // la misma conexion alterna entre autocommit y transaccion explicita
                    c.setAutoCommit(true);
                    Autocommit.operacion(c, r.nextInt(Autocommit.FORMAS), cuenta, ref);
                    c.setAutoCommit(false);
                    ok.incrementAndGet();
                    esperar(ini, tps);
                    continue;
                }
                int cuota = 1 + r.nextInt(500);
                String tipo = azar >= 90 ? "01" : "07";
                pago(c, cuenta, cuota, tipo, ref);
                if (azar >= 3 && azar < 11) {
                    c.rollback();
                } else {
                    c.commit();
                    if (azar >= 11 && azar < 16) { // operacion identica y legitima: NO es un duplicado
                        pago(c, cuenta, cuota, tipo, ref);
                        pago(c, cuenta, cuota, tipo, ref);
                        c.commit();
                    }
                }
                ok.incrementAndGet();
                esperar(ini, tps);
            }
        } catch (Exception e) {
            fallos.incrementAndGet();
            Comun.log("FALLO CARGA " + fuente + " " + e);
        }
    }

    private static void esperar(long ini, int tps) throws InterruptedException {
        long espera = 1_000 / tps - (System.nanoTime() - ini) / 1_000_000;
        if (espera > 0) {
            Thread.sleep(espera);
        }
    }

    static void pago(Connection c, int cuenta, int cuota, String tipo, String ref) throws Exception {
        BigDecimal imp = new BigDecimal("350.00");
        try (PreparedStatement p = c.prepareStatement("insert into tmov01(tipo,ncre,ncuo,imp,mon,ref) values (?,?,?,?,'PEN',?)")) {
            p.setString(1, tipo);
            p.setLong(2, cuenta);
            p.setInt(3, cuota);
            p.setBigDecimal(4, imp);
            p.setString(5, ref);
            p.executeUpdate();
        }
        try (PreparedStatement p = c.prepareStatement("update tcta02 set sal = sal - ? where ncta = ?")) {
            p.setBigDecimal(1, imp);
            p.setLong(2, cuenta);
            p.executeUpdate();
        }
        if (tipo.equals("07")) {
            try (PreparedStatement p = c.prepareStatement("update tcro05 set est = 'C' where ncre = ? and ncuo = ?")) {
                p.setLong(1, cuenta);
                p.setInt(2, cuota);
                p.executeUpdate();
            }
        }
    }

    /** Compara el costo, en el hilo de la aplicacion, de cada forma de obtener el numero de transaccion. */
    private static void latencia(String host) throws Exception {
        String[] nombres = {"sin captura", "GO pregunta aparte", "GO junto al commit", "log del motor"};
        List<List<Long>> t = new ArrayList<>();
        for (String n : nombres) {
            t.add(java.util.Collections.synchronizedList(new ArrayList<>()));
        }
        try (CapturaGo go = new CapturaGo()) {
            for (int ronda = 0; ronda < 6; ronda++) {
                for (int k = 0; k < 4; k++) {
                    int v = (k + ronda) % 4; // orden rotado: que el calentamiento no favorezca a nadie
                    boolean cuenta = ronda > 0;
                    List<Thread> hs = new ArrayList<>();
                    for (int h = 0; h < 4; h++) {
                        int cta = 101 + h;
                        hs.add(Thread.ofPlatform().start(() -> medir(go, host, v, cta, cuenta ? t.get(v) : null)));
                    }
                    for (Thread h : hs) {
                        h.join();
                    }
                }
            }
        }
        for (int v = 0; v < 4; v++) {
            long[] x = t.get(v).stream().mapToLong(Long::longValue).sorted().toArray();
            System.out.printf("LATENCIA %-20s n=%d p50=%.3f ms p95=%.3f ms p99=%.3f ms media=%.3f ms%n", nombres[v], x.length,
                    x[x.length / 2] / 1e6, x[(int) (x.length * .95)] / 1e6, x[(int) (x.length * .99)] / 1e6, Arrays.stream(x).average().orElse(0) / 1e6);
        }
    }

    private static void medir(CapturaGo go, String host, int v, int cta, List<Long> dest) {
        Modo[] m = {Modo.NINGUNO, Modo.PREGUNTA, Modo.JUNTO, Modo.NINGUNO};
        try (Connection real = DriverManager.getConnection(Comun.jdbc(host), v == 3 ? "go_log" : "go_app", "")) {
            real.setAutoCommit(false);
            long fin = System.nanoTime() + 2_000_000_000L;
            while (System.nanoTime() < fin) {
                long ini = System.nanoTime();
                Connection c = go.envolver(real, "latencia", "x", "x", m[v]);
                pago(c, cta, 1, "07", "x|0");
                c.commit();
                if (dest != null) {
                    dest.add(System.nanoTime() - ini);
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private Banco() { }
}
