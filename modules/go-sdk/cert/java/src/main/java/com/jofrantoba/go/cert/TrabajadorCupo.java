package com.jofrantoba.go.cert;

import com.jofrantoba.go.adaptador.cupo.ControlCuposValkey;
import com.jofrantoba.go.adaptador.cupo.OpcionesCupo;
import com.jofrantoba.go.adaptador.jdbc.FuenteDatosMultiTenantHikari;
import com.jofrantoba.go.adaptador.transporte.ModoTransporte;
import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.JedisPooled;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Un pool Java de la certificación multiproceso del cupo (P0-01/02). Es un proceso del sistema operativo aparte: lo
 * lanza el orquestador de {@code modules/go-sdk/cert/dotnet} ({@code multiproceso}), que también lo mata con
 * {@code kill -9} o lo aísla con Toxiproxy. Presta conexiones sin parar y cada segundo informa por la salida estándar:
 * <pre>
 * LISTO {nombre}
 * ESTADO {nombre} atendidas={n} errores={n} ultimo={error}
 * </pre>
 *
 * <p>Argumentos: {@code nombre hostPg puertoPg hostValkey puertoValkey rol usuario clave limite vigenciaMs hilos pool}.
 * El rol distingue a cada pool (cada uno llega por su proxy); todos comparten el cupo de la empresa {@code cert}.
 * Paridad con el trabajador .NET ({@code trabajador-cupo}).
 */
public final class TrabajadorCupo {

    private TrabajadorCupo() {
    }

    public static void main(String[] a) throws Exception {
        if (a.length != 12) {
            System.err.println("uso: nombre hostPg puertoPg hostValkey puertoValkey rol usuario clave limite vigenciaMs hilos pool");
            System.exit(2);
        }
        String nombre = a[0];
        String rol = a[5];
        String usuario = a[6];
        String clave = a[7];
        int hilos = Integer.parseInt(a[10]);
        // Tiempos cortos: con la red cortada, fallar rápido en vez de colgarse.
        var jedis = new JedisPooled(new HostAndPort(a[3], Integer.parseInt(a[4])),
                DefaultJedisClientConfig.builder().connectionTimeoutMillis(1000).socketTimeoutMillis(1000).build());
        var control = new ControlCuposValkey(jedis, Long.parseLong(a[8]), "go:", Duration.ofMillis(Long.parseLong(a[9])))
                .reteniendoInciertos();
        var descriptor = new Descriptor("d", "cert", rol, "POSTGRESQL", a[1], Integer.parseInt(a[2]), "postgres",
                "SET_ROLE", "x");
        var fuente = new FuenteDatosMultiTenantHikari((e, r) -> Optional.of(descriptor),
                d -> new CredencialEfimera(usuario, clave.toCharArray(), "", Instant.now().plusSeconds(3600)),
                new PropagadorIdentidadPostgres(), Integer.parseInt(a[11]), ModoTransporte.PLANO, null, null,
                new OpcionesCupo(control, Duration.ofSeconds(2)));

        var atendidas = new AtomicLong();
        var errores = new AtomicLong();
        var ultimo = new AtomicReference<String>("");
        for (int i = 0; i < hilos; i++) {
            Thread.ofPlatform().daemon().name("carga-" + i).start(() -> {
                while (true) {
                    try (Connection c = fuente.getConnection(new Concesion("c", "cert", rol, "ana@cert", Instant.now(),
                            Instant.now().plusSeconds(3600))); Statement s = c.createStatement()) {
                        s.execute("select pg_sleep(0.05)");
                        atendidas.incrementAndGet();
                    } catch (Exception e) {
                        errores.incrementAndGet();
                        ultimo.set(String.valueOf(e.getMessage()).replace('\n', ' '));
                        dormir(50);
                    }
                }
            });
        }
        System.out.println("LISTO " + nombre);
        System.out.flush();
        while (true) {
            dormir(1000);
            System.out.println("ESTADO " + nombre + " atendidas=" + atendidas.get() + " errores=" + errores.get()
                    + " ultimo=" + ultimo.get());
            System.out.flush();
        }
    }

    private static void dormir(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
