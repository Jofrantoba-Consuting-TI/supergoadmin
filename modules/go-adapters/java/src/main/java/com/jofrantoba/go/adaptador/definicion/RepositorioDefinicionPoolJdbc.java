package com.jofrantoba.go.adaptador.definicion;

import com.jofrantoba.go.contracts.dto.DefinicionPool;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.RepositorioDefinicionPool;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.Optional;
import java.util.OptionalLong;

/** {@link RepositorioDefinicionPool} sobre el PostgreSQL central (tablas en {@code sql/definiciones-pool.sql}). */
public final class RepositorioDefinicionPoolJdbc implements RepositorioDefinicionPool {

    private static final String SQL_DEFINICION = """
            SELECT p.id, f.motor, f.host, f.puerto, f.base_datos, p.modo_identidad, p.secreto_ref, p.tamano
              FROM go_definicion_pool p
              JOIN go_fuente f ON f.empresa = p.empresa AND f.fuente = p.fuente
              JOIN go_empresa e ON e.empresa = p.empresa
             WHERE p.empresa = ? AND p.fuente = ? AND p.rol = ? AND p.activo AND f.activa AND e.activa""";
    private static final String SQL_LIMITE = "SELECT limite_conexiones FROM go_fuente WHERE empresa = ? AND fuente = ?";

    private static final String SQL_SERVIDOR =
            "SELECT limite_conexiones FROM go_servidor WHERE motor = ? AND host = lower(?) AND puerto = ?";

    private final DataSource central;

    public RepositorioDefinicionPoolJdbc(DataSource central) {
        this.central = central;
    }

    @Override
    public Optional<DefinicionPool> definicion(String empresa, String fuente, String rol) {
        try (var cx = central.getConnection(); var ps = cx.prepareStatement(SQL_DEFINICION)) {
            ps.setString(1, empresa);
            ps.setString(2, fuente);
            ps.setString(3, rol);
            try (var rs = ps.executeQuery()) {
                return !rs.next() ? Optional.empty() : Optional.of(new DefinicionPool(
                        new Descriptor(rs.getString(1), empresa, rol, rs.getString(2), rs.getString(3), rs.getInt(4),
                                rs.getString(5), rs.getString(6), rs.getString(7), fuente), rs.getInt(8)));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("no se pudo leer la definición del pool", e);
        }
    }

    @Override
    public OptionalLong limiteConexiones(String empresa, String fuente) {
        try (var cx = central.getConnection(); var ps = cx.prepareStatement(SQL_LIMITE)) {
            ps.setString(1, empresa);
            ps.setString(2, fuente);
            try (var rs = ps.executeQuery()) {
                return rs.next() ? OptionalLong.of(rs.getLong(1)) : OptionalLong.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("no se pudo leer el límite de conexiones de la fuente", e);
        }
    }

    @Override
    public OptionalLong limiteServidor(String motor, String host, int puerto) {
        try (var cx = central.getConnection(); var ps = cx.prepareStatement(SQL_SERVIDOR)) {
            ps.setString(1, motor);
            ps.setString(2, host);
            ps.setInt(3, puerto);
            try (var rs = ps.executeQuery()) {
                return rs.next() ? OptionalLong.of(rs.getLong(1)) : OptionalLong.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("no se pudo leer el límite de conexiones del servidor", e);
        }
    }
}
