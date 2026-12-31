package com.jofrantoba.go.lab.observador;

/** Decide si una transaccion ya estaba incluida en una lectura, con el snapshot que PostgreSQL entrega ({@code xmin:xmax:xip}). */
final class Visible {
    private Visible() { }

    /** @param x numero de transaccion del log, de 32 bits; el snapshot los trae de 64 */
    static boolean en(long x, String snapshot) {
        String[] s = snapshot.split(":", -1);
        long xmin = Long.parseLong(s[0]);
        long xmax = Long.parseLong(s[1]);
        long y = xmax & ~0xFFFFFFFFL | x;
        if (y - xmax > 1L << 31) {
            y -= 1L << 32;
        } else if (xmax - y > 1L << 31) {
            y += 1L << 32;
        }
        if (y < xmin) {
            return true;
        }
        if (y >= xmax) {
            return false;
        }
        String propio = Long.toString(y);
        for (String t : s[2].split(",")) {
            if (t.equals(propio)) {
                return false;
            }
        }
        return true;
    }
}
