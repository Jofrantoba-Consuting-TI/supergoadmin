package com.jofrantoba.go.gobierno.repositorio;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Lo mínimo para hablar con PostgreSQL: una transacción por caso de uso. */
public final class Bd {

    private final DataSource fuente;

    public Bd(DataSource fuente) {
        this.fuente = fuente;
    }

    @FunctionalInterface
    public interface Trabajo<T> {
        T hacer(Tx tx) throws SQLException;
    }

    @FunctionalInterface
    public interface Fila<T> {
        T leer(ResultSet r) throws SQLException;
    }

    public <T> T enTx(Trabajo<T> trabajo) {
        return enTx(trabajo, true);
    }

    /** @param confirmar {@code false} deshace todo al terminar: sirve para simular */
    public <T> T enTx(Trabajo<T> trabajo, boolean confirmar) {
        try (Connection cx = fuente.getConnection()) {
            cx.setAutoCommit(false);
            try {
                T r = trabajo.hacer(new Tx(cx));
                if (confirmar) {
                    cx.commit();
                } else {
                    cx.rollback();
                }
                return r;
            } catch (SQLException | RuntimeException e) {
                cx.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw traducir(e);
        }
    }

    /** Las reglas de la base (clave ajena, CHECK, disparador) son errores de quien pide, no del servicio. */
    public static RuntimeException traducir(SQLException e) {
        String s = e.getSQLState();
        if (s != null && (s.startsWith("22") || s.startsWith("23") || s.equals("P0001"))) {
            String m = String.valueOf(e.getMessage()).lines().limit(2).reduce((a, b) -> a + " " + b.strip()).orElse("");
            return new IllegalArgumentException(m.replaceFirst("^ERROR: ", ""), e);
        }
        return new IllegalStateException("fallo en la base de gobierno", e);
    }

    /** Operaciones dentro de la transacción en curso. */
    public static final class Tx {
        private final Connection cx;

        private Tx(Connection cx) {
            this.cx = cx;
        }

        public <T> List<T> lista(String sql, Fila<T> fila, Object... args) throws SQLException {
            try (PreparedStatement ps = preparar(sql, args); ResultSet r = ps.executeQuery()) {
                List<T> l = new ArrayList<>();
                while (r.next()) {
                    l.add(fila.leer(r));
                }
                return l;
            }
        }

        public <T> Optional<T> uno(String sql, Fila<T> fila, Object... args) throws SQLException {
            return lista(sql, fila, args).stream().findFirst();
        }

        public int ejecutar(String sql, Object... args) throws SQLException {
            try (PreparedStatement ps = preparar(sql, args)) {
                return ps.executeUpdate();
            }
        }

        public void auditar(String actor, String accion, String recurso, String resultado, String detalle) throws SQLException {
            ejecutar("INSERT INTO go_audit.audit_event (actor, action, resource, result, detail) VALUES (?, ?, ?, ?, ?)",
                    actor, accion, recurso, resultado, detalle == null ? "" : detalle);
        }

        private PreparedStatement preparar(String sql, Object... args) throws SQLException {
            PreparedStatement ps = cx.prepareStatement(sql);
            for (int i = 0; i < args.length; i++) {
                Object a = args[i];
                if (a instanceof Instant t) {
                    ps.setTimestamp(i + 1, Timestamp.from(t));
                } else if (a instanceof String[] l) {
                    ps.setArray(i + 1, cx.createArrayOf("text", l));
                } else {
                    ps.setObject(i + 1, a);
                }
            }
            return ps;
        }
    }
}
