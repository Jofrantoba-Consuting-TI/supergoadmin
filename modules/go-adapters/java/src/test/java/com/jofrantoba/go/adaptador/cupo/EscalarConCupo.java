package com.jofrantoba.go.adaptador.cupo;

import com.jofrantoba.go.adaptador.jdbc.FuenteDatosMultiTenantHikari;
import com.jofrantoba.go.adaptador.rotacion.TerminadorSesionesJdbc;
import com.jofrantoba.go.adaptador.transporte.ModoTransporte;
import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.PropagadorIdentidad;
import redis.clients.jedis.JedisPooled;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Escenario común a los cuatro motores: dos servicios del mismo tenant pasan de 2 a 4 réplicas y se
 * cuentan, <b>en el servidor</b>, las conexiones abiertas.
 */
final class EscalarConCupo {

    private static final int LIMITE = 6;

    private EscalarConCupo() {
    }

    /**
     * @param operacion trabajo de unos 10 ms en el dialecto del motor
     * @param conteo    consulta que cuenta en el servidor las sesiones del usuario de la aplicación
     */
    static void verificar(JedisPooled jedis, String motor, int puerto, String bd, String usuario, String clave,
                          PropagadorIdentidad propagador, String operacion, Connection admin, String conteo)
            throws Exception {
        String empresa = "escala-" + motor;
        List<FuenteDatosMultiTenantHikari> replicas = new ArrayList<>();
        List<AtomicInteger> atendidas = new ArrayList<>();
        List<Thread> hilos = new ArrayList<>();
        new ControlCuposValkey(jedis, LIMITE, "go:").declararLibroNuevo();
        AtomicBoolean fin = new AtomicBoolean();
        AtomicReference<Exception> fallo = new AtomicReference<>();
        int maximo = 0;
        try (PreparedStatement contar = admin.prepareStatement(conteo)) {
            for (int ola = 0; ola < 2; ola++) {
                for (String rol : new String[]{"lectura", "escritura"}) {
                    var f = new FuenteDatosMultiTenantHikari(
                            (e, r) -> Optional.of(new Descriptor("d", e, r, motor, "127.0.0.1", puerto, bd, "SET_ROLE", "x")),
                            d -> new CredencialEfimera(usuario, clave.toCharArray(), "l", Instant.now().plusSeconds(3600)),
                            propagador, 10, ModoTransporte.PLANO, null, null,
                            new OpcionesCupo(new ControlCuposValkey(jedis, LIMITE, "go:").reteniendoInciertos(), Duration.ofSeconds(10)));
                    var n = new AtomicInteger();
                    replicas.add(f);
                    atendidas.add(n);
                    for (int h = 0; h < 6; h++) {
                        Thread t = new Thread(() -> {
                            while (!fin.get()) {
                                Instant ahora = Instant.now();
                                try (Connection c = f.getConnection(new Concesion("c", empresa, rol, "ana@" + empresa,
                                        ahora, ahora.plusSeconds(900)));
                                     Statement s = c.createStatement()) {
                                    s.execute(operacion);
                                    n.incrementAndGet();
                                } catch (SQLException | RuntimeException e) {
                                    fallo.compareAndSet(null, e);
                                }
                            }
                        });
                        t.start();
                        hilos.add(t);
                    }
                }
                long hasta = System.nanoTime() + Duration.ofSeconds(4).toNanos();
                while (System.nanoTime() < hasta) {
                    try (var r = contar.executeQuery()) {
                        r.next();
                        maximo = Math.max(maximo, r.getInt(1));
                    }
                    Thread.sleep(10);
                }
            }
        } finally {
            fin.set(true);
            for (Thread t : hilos) t.join();
            replicas.forEach(FuenteDatosMultiTenantHikari::close);
        }
        String traza = traza(fallo.get()); // un exceso suele venir de una conexión que falló: se muestra junto
        assertTrue(maximo > 0 && maximo <= LIMITE, "abiertas en " + motor + ": " + maximo + "\n" + traza);
        assertNull(fallo.get(), traza);
        for (AtomicInteger n : atendidas) {
            assertTrue(n.get() > 20, "todas las réplicas atienden: " + atendidas);
        }
        Thread.sleep(300);
        assertEquals(0, new ControlCuposValkey(jedis, LIMITE, "go:").enUso(empresa));
        aislar(jedis, new Descriptor("d", empresa, "lectura", motor, "127.0.0.1", puerto, bd, "SET_ROLE", "x"),
                usuario, clave, propagador, admin);
    }

    /** Una réplica pierde Valkey con una conexión abierta: su lugar no se libera hasta que este servidor confirme el cierre. */
    private static void aislar(JedisPooled jedis, Descriptor d, String usuario, String clave,
                               PropagadorIdentidad propagador, Connection admin) throws Exception {
        var control = new ControlCuposValkey(jedis, 1, "go:", Duration.ofSeconds(1)).reteniendoInciertos();
        var cortado = new AtomicBoolean();
        var conCorte = (ControlCupos) Proxy.newProxyInstance(EscalarConCupo.class.getClassLoader(),
                new Class<?>[]{ControlCupos.class}, (p, m, a) -> {
                    if (cortado.get() && !m.getName().equals("vigencia") && !m.getName().equals("retiene")) {
                        throw new IllegalStateException("Valkey no responde");
                    }
                    return m.invoke(control, a);
                });
        var sinCerrar = (Connection) Proxy.newProxyInstance(EscalarConCupo.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (p, m, a) -> m.getName().equals("close") ? null : m.invoke(admin, a));
        var conciliador = new ConciliadorCupos(control, (e, r) -> Optional.of(d), new TerminadorSesionesJdbc(x -> sinCerrar));
        Instant ahora = Instant.now();
        try (var f = new FuenteDatosMultiTenantHikari((e, r) -> Optional.of(d),
                x -> new CredencialEfimera(usuario, clave.toCharArray(), "l", Instant.now().plusSeconds(3600)),
                propagador, 10, ModoTransporte.PLANO, null, null, new OpcionesCupo(conCorte, Duration.ofSeconds(10)));
             Connection c = f.getConnection(new Concesion("c", d.empresa(), d.rol(), "ana", ahora, ahora.plusSeconds(900)))) {
            cortado.set(true);
            Thread.sleep(1500);
            assertFalse(control.adquirir(d.empresa(), "otra", "q"), "lugar liberado con la sesión abierta en " + d.motor());
            assertEquals(new ConciliadorCupos.Resultado(0, 1), conciliador.conciliar(), d.motor());
        }
        long fin = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (conciliador.conciliar().retenidos() > 0) {
            assertTrue(System.nanoTime() < fin, "no se comprobó el cierre en " + d.motor());
            Thread.sleep(100);
        }
        assertTrue(control.adquirir(d.empresa(), "otra", "q"));
    }

    private static String traza(Exception e) {
        if (e == null) {
            return "sin errores en las réplicas";
        }
        StringWriter w = new StringWriter();
        e.printStackTrace(new PrintWriter(w, true));
        return w.toString();
    }
}
