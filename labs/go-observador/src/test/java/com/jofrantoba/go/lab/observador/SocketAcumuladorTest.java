package com.jofrantoba.go.lab.observador;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.util.Random;
import org.junit.jupiter.api.Test;

class SocketAcumuladorTest {
    @Test
    void entrega_todos_los_bytes_en_orden_aunque_venza_la_espera() throws Exception {
        byte[] datos = new byte[3_000_000];
        new Random(7).nextBytes(datos);
        try (var srv = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                var cli = new SocketAcumulador(new java.util.Properties()).createSocket(srv.getInetAddress(), srv.getLocalPort());
                var otro = srv.accept()) {
            cli.setSoTimeout(20);
            var in = cli.getInputStream();
            assertThrows(SocketTimeoutException.class, in::read);
            var h = new Thread(() -> {
                try {
                    var r = new Random(3);
                    for (int i = 0; i < datos.length;) {
                        int n = Math.min(datos.length - i, 1 + r.nextInt(r.nextInt(50) == 0 ? 400_000 : 9000));
                        otro.getOutputStream().write(datos, i, n);
                        i += n;
                        if (r.nextInt(40) == 0) {
                            Thread.sleep(30);
                        }
                    }
                    otro.shutdownOutput();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            h.start();
            var sal = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            while (true) {
                try {
                    int uno = in.read();
                    if (uno < 0) {
                        break;
                    }
                    sal.write(uno);
                    int n = in.read(b, 5, 8000);
                    if (n > 0) {
                        sal.write(b, 5, n);
                    }
                } catch (SocketTimeoutException e) {
                    // el emisor hizo una pausa: se sigue leyendo
                }
            }
            h.join();
            assertEquals(datos.length, sal.size());
            assertArrayEquals(datos, sal.toByteArray());
        }
    }
}
