package com.jofrantoba.go.sdk;

import java.net.SocketTimeoutException;
import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransactionRollbackException;
import java.sql.SQLTransientException;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;

/**
 * Política de reintento para transacciones bajo alta concurrencia (ADR-018, alta transaccionalidad).
 * Reintenta solo errores <b>transitorios</b> (deadlock, fallo de serialización, timeout, caída de
 * conexión, recursos insuficientes) con <b>backoff exponencial + jitter</b>; todo lo demás falla de
 * inmediato (fail-closed). La clasificación es portable: usa {@link SQLException#getSQLState()}
 * (SQLSTATE) y los marcadores JDBC transitorios, no un driver concreto. Paridad con el SDK .NET.
 */
public final class PoliticaReintento {

    private final int maxIntentos;
    private final Duration retardoBase;
    private final Duration retardoTope;
    private final double factor;
    private final Predicate<Throwable> esTransitorio;

    public static final PoliticaReintento POR_DEFECTO = builder().build();
    public static final PoliticaReintento SIN_REINTENTO = builder().maxIntentos(1).build();

    private PoliticaReintento(Builder b) {
        this.maxIntentos = b.maxIntentos;
        this.retardoBase = b.retardoBase;
        this.retardoTope = b.retardoTope;
        this.factor = b.factor;
        this.esTransitorio = b.esTransitorio;
    }

    public int maxIntentos() {
        return maxIntentos;
    }

    public boolean esTransitorio(Throwable t) {
        return esTransitorio.test(t);
    }

    /** Retardo antes del próximo intento (backoff exponencial acotado, con jitter 50–100%). */
    public Duration retardo(int intentosRealizados) {
        double ms = retardoBase.toMillis() * Math.pow(factor, Math.max(0, intentosRealizados - 1));
        ms = Math.min(ms, retardoTope.toMillis());
        double j = ThreadLocalRandom.current().nextDouble();
        return Duration.ofMillis((long) (ms * (0.5 + 0.5 * j)));
    }

    /**
     * Transitorio por SQLSTATE (recorre la cadena de causas) y por marcadores JDBC: deadlock 40P01,
     * serialización 40001, timeout 57014, clase 08 (conexión), clase 53 (recursos), 57P (intervención);
     * además {@link SQLTransientException}, {@link SQLRecoverableException},
     * {@link SQLTransactionRollbackException} y {@link SocketTimeoutException}. Lo demás es permanente.
     */
    public static boolean esTransitorioPorDefecto(Throwable t) {
        Throwable cur = t;
        for (int guarda = 0; cur != null && guarda < 32; cur = cur.getCause(), guarda++) {
            if (cur instanceof SocketTimeoutException
                    || cur instanceof SQLTransientException
                    || cur instanceof SQLRecoverableException
                    || cur instanceof SQLTransactionRollbackException) {
                return true;
            }
            if (cur instanceof SQLException se) {
                String s = se.getSQLState();
                if (s != null && !s.isEmpty()) {
                    if (s.equals("40P01") || s.equals("40001") || s.equals("57014")) {
                        return true; // deadlock · serialización · timeout de sentencia
                    }
                    if (s.startsWith("08") || s.startsWith("53") || s.startsWith("57P")) {
                        return true; // conexión · recursos · intervención del operador
                    }
                }
            }
            if (cur.getCause() == cur) {
                break; // defensivo: causa cíclica
            }
        }
        return false;
    }

    /**
     * ¿La BD <b>respondió</b> que no confirmó? Solo entonces es seguro repetir tras fallar un {@code commit}:
     * restricción diferida (clase 23 y 44) o transacción deshecha (clase 40, salvo 40003, que es "no se sabe";
     * ORA-02091). Un corte o un tiempo agotado no dicen nada.
     */
    static boolean commitRechazado(SQLException e) {
        String s = e.getSQLState() == null ? "" : e.getSQLState();
        return s.startsWith("23") || s.startsWith("44") || (s.startsWith("40") && !s.equals("40003"))
                || (e.getErrorCode() == 2091 && String.valueOf(e.getMessage()).startsWith("ORA-"));
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private int maxIntentos = 4;
        private Duration retardoBase = Duration.ofMillis(20);
        private Duration retardoTope = Duration.ofSeconds(2);
        private double factor = 2.0;
        private Predicate<Throwable> esTransitorio = PoliticaReintento::esTransitorioPorDefecto;

        public Builder maxIntentos(int v) { this.maxIntentos = v; return this; }
        public Builder retardoBase(Duration v) { this.retardoBase = v; return this; }
        public Builder retardoTope(Duration v) { this.retardoTope = v; return this; }
        public Builder factor(double v) { this.factor = v; return this; }
        public Builder esTransitorio(Predicate<Throwable> v) { this.esTransitorio = v; return this; }

        public PoliticaReintento build() {
            return new PoliticaReintento(this);
        }
    }
}
