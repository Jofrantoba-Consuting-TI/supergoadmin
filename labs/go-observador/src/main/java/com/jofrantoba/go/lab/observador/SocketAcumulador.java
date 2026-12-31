package com.jofrantoba.go.lab.observador;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.util.Properties;
import java.util.concurrent.locks.LockSupport;
import javax.net.SocketFactory;

/**
 * Socket que lee en bloque. PostgreSQL envia un paquete por cada transaccion; si el lector despierta
 * con cada uno, ambos gastan el tiempo en llamadas al sistema. Con flujo intenso, tras el primer dato se
 * espera un instante y se recoge todo lo acumulado; con flujo tranquilo no se espera, para no sumar retraso. Lo carga el driver por la propiedad {@code socketFactory}.
 */
public final class SocketAcumulador extends SocketFactory {
    private static final int BLOQUE = 1 << 20;
    private final int suficiente;
    private final long pausaNs;

    /** Desde este flujo conviene agrupar. Muy por debajo de lo que se alcanza sin agrupar (unos 20 MB/s). */
    private static final long INTENSO_BYTES_S = 12L << 20;
    private static final long VENTANA_MEDIDA_NS = 50_000_000;
    /** El hilo que abre la conexion es el que la lee: asi sabe si el flujo es intenso. */
    private static final ThreadLocal<boolean[]> INTENSO = ThreadLocal.withInitial(() -> new boolean[1]);

    /** Lo llama el driver con las propiedades de la conexion: ventana y, en {@code socketFactoryArg}, la pausa en microsegundos. */
    public SocketAcumulador(Properties p) {
        suficiente = Integer.parseInt(p.getProperty("receiveBufferSize", "32768")) / 2;
        pausaNs = Long.parseLong(p.getProperty("socketFactoryArg", "3000")) * 1000;
    }

    static boolean[] intenso() {
        return INTENSO.get();
    }

    @Override
    public Socket createSocket() {
        return new Socket() {
            private InputStream entrada;

            @Override
            public synchronized InputStream getInputStream() throws IOException {
                if (entrada == null) {
                    entrada = new Entrada(super.getInputStream());
                }
                return entrada;
            }
        };
    }

    /** Solo la usa el hilo que lee la conexion. */
    final class Entrada extends FilterInputStream {
        private final byte[] b = new byte[BLOQUE];
        private int ini;
        private int fin;
        private final boolean[] intenso = intenso();
        private long desde = System.nanoTime();
        private long recibidos;
        private boolean antesMucho;

        Entrada(InputStream in) {
            super(in);
        }

        private boolean llenar() throws IOException {
            int n = in.read(b, 0, b.length); // puede vencer el tiempo de espera: no se pierde nada
            if (n < 0) {
                return false;
            }
            ini = 0;
            fin = n;
            if (intenso[0] && n < suficiente && pausaNs > 0) {
                LockSupport.parkNanos(pausaNs);
                int hay = Math.min(in.available(), b.length - fin);
                if (hay > 0) {
                    fin += Math.max(0, in.read(b, fin, hay));
                }
            }
            medir();
            return true;
        }

        private void medir() {
            recibidos += fin;
            long t = System.nanoTime() - desde;
            if (t > VENTANA_MEDIDA_NS) {
                boolean mucho = recibidos * 1_000_000_000L / t > INTENSO_BYTES_S;
                intenso[0] = mucho && antesMucho; // una rafaga suelta no cambia de modo
                antesMucho = mucho;
                recibidos = 0;
                desde += t;
            }
        }

        @Override
        public int read() throws IOException {
            return ini == fin && !llenar() ? -1 : b[ini++] & 0xFF;
        }

        @Override
        public int read(byte[] d, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            if (ini == fin && !llenar()) {
                return -1;
            }
            int n = Math.min(len, fin - ini);
            System.arraycopy(b, ini, d, off, n);
            ini += n;
            return n;
        }

        @Override
        public long skip(long n) {
            int s = (int) Math.min(n, fin - ini);
            ini += s;
            return s;
        }

        @Override
        public int available() throws IOException {
            return fin - ini + in.available();
        }
    }

    @Override
    public Socket createSocket(String h, int p) throws IOException {
        return conectar(new java.net.InetSocketAddress(h, p));
    }

    @Override
    public Socket createSocket(InetAddress h, int p) throws IOException {
        return conectar(new java.net.InetSocketAddress(h, p));
    }

    @Override
    public Socket createSocket(String h, int p, InetAddress l, int lp) throws IOException {
        return createSocket(h, p);
    }

    @Override
    public Socket createSocket(InetAddress h, int p, InetAddress l, int lp) throws IOException {
        return createSocket(h, p);
    }

    private Socket conectar(java.net.InetSocketAddress d) throws IOException {
        Socket s = createSocket();
        s.connect(d);
        return s;
    }
}
