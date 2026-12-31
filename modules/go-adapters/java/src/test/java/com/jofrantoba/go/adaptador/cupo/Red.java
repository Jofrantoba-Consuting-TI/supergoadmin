package com.jofrantoba.go.adaptador.cupo;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

/** Red entre la réplica y un servidor que se puede estropear: así se provocan los casos en que nadie sabe qué pasó. */
final class Red implements AutoCloseable {

    private final ServerSocket entrada = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    private final List<Socket> haciaServidor = new CopyOnWriteArrayList<>();
    private final int destino;
    /** Nada llega al otro lado, en ningún sentido; las conexiones siguen abiertas. */
    volatile boolean muda;
    /** Las conexiones nuevas esperan. */
    volatile boolean detenida;
    /** Ante esta respuesta del servidor, corta a la aplicación pero deja abierto el lado del servidor. */
    volatile Predicate<byte[]> cortarAnte = b -> false;
    volatile boolean corto;

    Red(int destino) throws IOException {
        this.destino = destino;
        Thread.ofVirtual().start(() -> {
            try {
                while (true) {
                    Socket app = entrada.accept();
                    Thread.ofVirtual().start(() -> atender(app));
                }
            } catch (IOException e) {
                // se cerró
            }
        });
    }

    int puerto() {
        return entrada.getLocalPort();
    }

    private void atender(Socket app) {
        try {
            while (detenida) {
                Thread.sleep(20);
            }
            Socket s = new Socket("127.0.0.1", destino);
            haciaServidor.add(s);
            Thread.ofVirtual().start(() -> copiar(app, s, true));
            copiar(s, app, false);
        } catch (IOException | InterruptedException e) {
            // cortada
        }
    }

    private void copiar(Socket de, Socket a, boolean ida) {
        byte[] b = new byte[16384];
        try {
            for (int n; (n = de.getInputStream().read(b)) > 0; ) {
                if (!ida && cortarAnte.test(java.util.Arrays.copyOf(b, n))) {
                    corto = true;
                    a.close();
                    return;
                }
                if (!muda) {
                    a.getOutputStream().write(b, 0, n);
                }
            }
            if (!muda) {
                a.close();
            }
        } catch (IOException e) {
            try {
                if (!muda && !corto) {
                    a.close();
                }
            } catch (IOException x) {
                // ya estaba cerrada
            }
        }
    }

    /** El servidor por fin se entera de que no hay nadie. */
    void cortarServidor() throws IOException {
        for (Socket s : haciaServidor) {
            s.close();
        }
    }

    @Override
    public void close() throws IOException {
        entrada.close();
        cortarServidor();
    }
}
