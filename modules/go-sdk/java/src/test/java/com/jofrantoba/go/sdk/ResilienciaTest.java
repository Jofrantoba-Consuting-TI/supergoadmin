package com.jofrantoba.go.sdk;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.puerto.FuenteDatosMultiTenant;
import com.jofrantoba.go.cp.adaptador.RegistroConcesionCifradoEnMemoria;
import com.jofrantoba.go.cp.proceso.ProcesoConcesion;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Resiliencia de la fachada: {@link PoliticaReintento} + {@link ClienteGo#enTransaccion}. Dobles sin
 * infraestructura; el trabajo lanza {@link SQLException} con SQLSTATE para simular transitorios.
 * Paridad con la suite .NET (ResilienciaTests).
 */
class ResilienciaTest {

    private static final byte[] K_INDEX = "indice-lab-32-bytes-xxxxxxxxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final byte[] K_SEAL = "sello-lab-32-bytes-aes256-xxxxxx".getBytes(StandardCharsets.UTF_8);

    /** Fuente cuyas conexiones (Proxy) cuentan commit/rollback y soportan autocommit. */
    private static final class FuenteFakeTx implements FuenteDatosMultiTenant {
        int commits, rollbacks, conexiones;

        @Override
        public Connection getConnection(Concesion c) {
            conexiones++;
            return (Connection) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class[]{Connection.class},
                    (p, m, a) -> switch (m.getName()) {
                        case "commit" -> { commits++; yield null; }
                        case "rollback" -> { rollbacks++; yield null; }
                        case "getAutoCommit" -> true;
                        case "isClosed" -> false;
                        case "toString" -> "FakeTx";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == a[0];
                        default -> {
                            Class<?> rt = m.getReturnType();
                            if (rt == boolean.class) yield false;
                            if (rt.isPrimitive()) yield 0;
                            yield null;
                        }
                    });
        }
    }

    private static final PoliticaReintento RAPIDA = PoliticaReintento.builder()
            .maxIntentos(5).retardoBase(Duration.ofMillis(1)).retardoTope(Duration.ofMillis(5)).build();

    private static ClienteGo cliente(FuenteFakeTx fuente) {
        ProcesoConcesion concesiones = new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K_INDEX, K_SEAL));
        return ClienteGo.builder().concesiones(concesiones).fuente(fuente).construir();
    }

    @Test
    void clasifica_transitorios_por_sqlstate() {
        assertTrue(PoliticaReintento.esTransitorioPorDefecto(new SQLException("x", "40P01")));  // deadlock
        assertTrue(PoliticaReintento.esTransitorioPorDefecto(new SQLException("x", "40001")));  // serialización
        assertTrue(PoliticaReintento.esTransitorioPorDefecto(new SQLException("x", "57014")));  // timeout
        assertTrue(PoliticaReintento.esTransitorioPorDefecto(new SQLException("x", "08006")));  // conexión
        assertTrue(PoliticaReintento.esTransitorioPorDefecto(new SQLException("x", "53200")));  // out of memory
        assertTrue(PoliticaReintento.esTransitorioPorDefecto(new SQLException("x", "57P01")));  // admin shutdown
        assertFalse(PoliticaReintento.esTransitorioPorDefecto(new SQLException("x", "42601"))); // sintaxis (permanente)
        assertFalse(PoliticaReintento.esTransitorioPorDefecto(new SQLException("x", "23505"))); // unique (permanente)
    }

    @Test
    void timeout_y_causas_anidadas_y_normales() {
        assertTrue(PoliticaReintento.esTransitorioPorDefecto(new SocketTimeoutException()));
        assertTrue(PoliticaReintento.esTransitorioPorDefecto(new RuntimeException("wrap", new SQLException("x", "40P01"))));
        assertFalse(PoliticaReintento.esTransitorioPorDefecto(new IllegalStateException("normal")));
    }

    @Test
    void reintenta_y_tiene_exito_tras_deadlocks() {
        FuenteFakeTx fuente = new FuenteFakeTx();
        int[] llamadas = {0};
        int r = cliente(fuente).enTransaccion("empresa-a", "lectura", "ana@empresa-a", Duration.ofMinutes(5),
                (s, cx) -> {
                    llamadas[0]++;
                    if (llamadas[0] <= 2) {
                        throw new SQLException("deadlock", "40P01"); // dos deadlocks
                    }
                    return 42;
                }, RAPIDA);

        assertEquals(42, r);
        assertEquals(3, llamadas[0]);
        assertEquals(1, fuente.commits);     // solo el intento bueno commitea
        assertEquals(2, fuente.rollbacks);   // los dos fallidos hacen rollback
        assertEquals(3, fuente.conexiones);  // sesión+conexión fresca por intento
    }

    @Test
    void error_permanente_no_se_reintenta() {
        FuenteFakeTx fuente = new FuenteFakeTx();
        int[] llamadas = {0};
        assertThrows(ClienteGoException.class, () -> cliente(fuente).enTransaccion(
                "empresa-a", "lectura", "ana@empresa-a", Duration.ofMinutes(5),
                (s, cx) -> { llamadas[0]++; throw new SQLException("sintaxis", "42601"); }, RAPIDA));

        assertEquals(1, llamadas[0]);
        assertEquals(1, fuente.rollbacks);
        assertEquals(0, fuente.commits);
    }

    @Test
    void agota_reintentos_y_falla_cerrado() {
        FuenteFakeTx fuente = new FuenteFakeTx();
        PoliticaReintento pol = PoliticaReintento.builder().maxIntentos(3).retardoBase(Duration.ofMillis(1)).build();
        int[] llamadas = {0};

        ReintentosAgotadosException ex = assertThrows(ReintentosAgotadosException.class,
                () -> cliente(fuente).enTransaccion("empresa-a", "lectura", "ana@empresa-a", Duration.ofMinutes(5),
                        (s, cx) -> { llamadas[0]++; throw new SQLException("deadlock", "40P01"); }, pol));

        assertEquals(3, ex.intentos());
        assertInstanceOf(SQLException.class, ex.getCause());
        assertEquals(3, llamadas[0]);
        assertEquals(3, fuente.rollbacks);
    }

    @Test
    void exito_al_primer_intento_no_reintenta() {
        FuenteFakeTx fuente = new FuenteFakeTx();
        int r = cliente(fuente).enTransaccion("empresa-a", "lectura", "ana@empresa-a", Duration.ofMinutes(5),
                (s, cx) -> 7, RAPIDA);

        assertEquals(7, r);
        assertEquals(1, fuente.commits);
        assertEquals(0, fuente.rollbacks);
    }
}
