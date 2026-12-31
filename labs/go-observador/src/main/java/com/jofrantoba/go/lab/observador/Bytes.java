package com.jofrantoba.go.lab.observador;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Escribe JSON directo en bytes UTF-8, sin objetos intermedios: PostgreSQL ya entrega UTF-8. */
final class Bytes {
    private static final byte[] HEX = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
    private byte[] b = new byte[4096];
    private int n;

    static byte[] de(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    Bytes vaciar() {
        n = 0;
        return this;
    }

    int largo() {
        return n;
    }

    void recortar(int largo) {
        n = largo;
    }

    private void cabe(int mas) {
        if (n + mas > b.length) {
            b = Arrays.copyOf(b, Math.max(b.length * 2, n + mas));
        }
    }

    Bytes crudo(byte[] v) {
        return crudo(v, 0, v.length);
    }

    Bytes crudo(byte[] v, int ini, int largo) {
        cabe(largo);
        System.arraycopy(v, ini, b, n, largo);
        n += largo;
        return this;
    }

    /** Copia un tramo ya escrito: el valor anterior de una columna. */
    void repetir(int ini, int fin) {
        cabe(fin - ini);
        System.arraycopy(b, ini, b, n, fin - ini);
        n += fin - ini;
    }

    Bytes uno(char c) {
        cabe(1);
        b[n++] = (byte) c;
        return this;
    }

    Bytes numero(long v) {
        if (v < 0) {
            return crudo(de(Long.toString(v)));
        }
        cabe(20);
        int digitos = 1;
        for (long x = v; x >= 10; x /= 10) {
            digitos++;
        }
        for (int i = n + digitos - 1; i >= n; i--) {
            b[i] = (byte) ('0' + v % 10);
            v /= 10;
        }
        n += digitos;
        return this;
    }

    /** Texto entre comillas, escapando solo lo que JSON obliga; copia por tramos. */
    Bytes texto(byte[] v, int ini, int largo) {
        cabe(largo + 2);
        b[n++] = '"';
        int desde = ini;
        int fin = ini + largo;
        for (int i = ini; i < fin; i++) {
            byte c = v[i];
            if (c >= 0 && c < 0x20 || c == '"' || c == '\\') {
                crudo(v, desde, i - desde);
                cabe(6 + fin - i);
                b[n++] = '\\';
                if (c >= 0x20) {
                    b[n++] = c;
                } else {
                    b[n++] = 'u';
                    b[n++] = '0';
                    b[n++] = '0';
                    b[n++] = HEX[c >> 4];
                    b[n++] = HEX[c & 15];
                }
                desde = i + 1;
            }
        }
        crudo(v, desde, fin - desde);
        return uno('"');
    }

    Bytes texto(String s) {
        byte[] v = de(s);
        return texto(v, 0, v.length);
    }

    byte[] copia() {
        return Arrays.copyOf(b, n);
    }

    @Override
    public String toString() {
        return new String(b, 0, n, StandardCharsets.UTF_8);
    }
}
