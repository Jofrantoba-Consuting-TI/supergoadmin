package com.jofrantoba.go.lab.observador;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** Escribe sin parar en las tablas de prueba de cargas y esquemas. Uso: Ejercitador segundos [novacia] */
public final class Ejercitador {
    private static long fin;
    private static boolean vacia;

    public static void main(String[] a) throws Exception {
        fin = System.currentTimeMillis() + 1000L * Integer.parseInt(a[0]);
        vacia = a.length == 1;
        List<Thread> hilos = new ArrayList<>();
        for (String[] f : Comun.fuentes()) {
            for (int i = 0; i < 2; i++) {
                int n = i;
                hilos.add(Thread.ofPlatform().start(() -> tipos(f[1], n)));
            }
            hilos.add(Thread.ofPlatform().start(() -> esquema(f)));
        }
        for (Thread t : hilos) {
            t.join();
        }
    }

    private static Connection abrir(String host) throws SQLException {
        return DriverManager.getConnection(Comun.jdbc(host), "postgres", "");
    }

    private static String clave(Random r) {
        String[] b = {"x", "ñ|\"[", "", "a,b\\", "日本", "0"};
        return "a=" + r.nextInt(300) + " and b='" + b[r.nextInt(b.length)] + "'";
    }

    private static String valores(Random r) {
        return "bo=" + (r.nextInt(3) == 0 ? "null" : r.nextBoolean()) + ", nu=" + (r.nextInt(9) == 0 ? "'NaN'" : "random()*1000000")
                + ", fl=" + (r.nextInt(9) == 0 ? "'Infinity'" : "random()*1e20") + ", ts=clock_timestamp(), da=date '0044-03-15 BC' + " + r.nextInt(900000)
                + ", iv=make_interval(months=>" + r.nextInt(30) + ",days=>" + r.nextInt(40) + ",secs=>-" + r.nextInt(9999) + ".5), js='{\"k\":\"ñ\\\\n\",\"z\":[1, 2.50]}'"
                + ", by=decode(md5(random()::text),'hex'), ar=array[" + r.nextInt(9) + ",null], uu=gen_random_uuid()";
    }

    private static void tipos(String host, int hilo) {
        Random r = new Random(hilo + host.hashCode());
        int n = 0;
        int conflictos = 0;
        long vaciado = System.currentTimeMillis() + 6000;
        try (Connection c = abrir(host); Statement s = c.createStatement()) {
            c.setAutoCommit(false);
            while (System.currentTimeMillis() < fin) {
                try {
                    for (int i = 1 + r.nextInt(4); i > 0; i--) {
                        String k = clave(r);
                        String grande = "(select string_agg(md5(random()::text),'') from generate_series(1,100))"; // sale de la fila: el log no lo repite
                        switch (r.nextInt(10)) {
                            case 0, 1, 2 -> s.executeUpdate("insert into ttip03(a,b,gr) values (" + k.replace("a=", "").replace(" and b=", ",") + "," + grande + ") on conflict (b,a) do update set gr=excluded.gr"); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- SQL fijo de la prueba
                            case 3, 4, 5, 6 -> s.executeUpdate("update ttip03 set " + valores(r) + " where " + k); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- SQL fijo de la prueba
                            case 7 -> s.executeUpdate("delete from ttip03 where " + k); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- SQL fijo de la prueba
                            case 8 -> s.executeUpdate("update ttip03 set a=" + r.nextInt(300) + ", b='" + "x0".charAt(r.nextInt(2)) + "'" + (r.nextInt(20) == 0 ? "" : ", gr='nuevo'") + " where " + k); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- SQL fijo de la prueba
                            default -> s.executeUpdate("update ttip03 set nu=nu+1, bo=not bo where a between 10 and 20");
                        }
                    }
                    if (vacia && hilo == 0 && System.currentTimeMillis() > vaciado) {
                        s.execute("truncate ttip03");
                        vaciado += 6000;
                    }
                    if (r.nextInt(10) == 0) {
                        c.rollback();
                    } else {
                        c.commit();
                        n++;
                    }
                    Lector.dormir(5);
                } catch (SQLException e) { // clave repetida o interbloqueo: son parte de la prueba
                    c.rollback();
                    conflictos++;
                }
            }
        } catch (SQLException e) {
            System.out.println("FAIL  ejercitador: " + e.getMessage());
        }
        Comun.log("EJERCICIO tipos " + host + " transacciones=" + n + " rechazadas=" + conflictos);
    }

    /** Una operacion por transaccion, y lo que la BD dice que quedo: con eso se comprueba que ningun cambio se interpreto mal. */
    private static void esquema(String[] f) {
        Random r = new Random(7);
        int n = 0;
        int cambios = 0;
        try (Connection c = abrir(f[1]); Statement s = c.createStatement(); PrintWriter w = new PrintWriter(new java.io.FileWriter("/tmp/esperado", true), true)) {
            List<String[]> cols = columnas(s);
            while (System.currentTimeMillis() < fin) {
                String[] col = cols.get(1 + r.nextInt(cols.size() - 1));
                String valor = col[1].equals("text") ? "'t" + r.nextInt(99999) + "'" : Integer.toString(r.nextInt(99999));
                String id = cols.get(0)[0];
                String uno = " where " + id + "=(select " + id + " from tddl04 offset " + r.nextInt(900) + " limit 1)";
                int op = r.nextInt(10);
                String q = op < 4 ? "insert into tddl04(" + col[0] + ") values (" + valor + ")" : op < 9 ? "update tddl04 set " + col[0] + "=" + valor + uno : "delete from tddl04" + uno;
                try (ResultSet x = s.executeQuery(q + " returning pg_current_xact_id()::text, to_jsonb(tddl04)::text")) {
                    if (x.next()) {
                        w.println(f[0] + "\t" + x.getString(1) + "\t" + (op < 4 ? "I" : op < 9 ? "U" : "D") + "\t" + x.getString(2));
                        n++;
                    }
                } catch (SQLException e) {
                    cols = columnas(s);
                    cambios++;
                }
                Lector.dormir(4);
            }
        } catch (Exception e) {
            System.out.println("FAIL  ejercitador: " + e.getMessage());
        }
        Comun.log("EJERCICIO esquema " + f[1] + " operaciones=" + n + " redescubrimientos=" + cambios);
    }

    private static List<String[]> columnas(Statement s) throws SQLException {
        List<String[]> l = new ArrayList<>();
        try (ResultSet r = s.executeQuery("select attname, format_type(atttypid,null) from pg_attribute where attrelid='tddl04'::regclass and attnum>0 and not attisdropped order by attnum")) {
            while (r.next()) {
                l.add(new String[] {r.getString(1), r.getString(2)});
            }
        }
        return l;
    }

    private Ejercitador() { }
}
