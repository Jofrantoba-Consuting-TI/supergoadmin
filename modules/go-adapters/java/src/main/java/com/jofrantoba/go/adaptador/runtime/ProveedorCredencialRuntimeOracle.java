package com.jofrantoba.go.adaptador.runtime;

import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.ProveedorCredencial;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.regex.Pattern;

/**
 * Proveedor de credenciales <b>propiedad del runtime</b> (P0-04, perfil <i>runtime-owned</i>) para <b>Oracle</b>. El runtime
 * genera la contraseña con un CSPRNG, calcula sus verificadores (11g {@code S:} y 12c {@code T:}) y crea el usuario con
 * {@code CREATE USER ... IDENTIFIED BY VALUES 'S:...;T:...'}: la contraseña en claro <b>no</b> viaja al motor, ni a sus
 * logs, ni al plano de control, ni a OpenBao. Ver {@link VerificadorOracle}.
 *
 * <p>{@link Descriptor#secretoRef()} nombra el <b>rol</b> cuyos privilegios hereda (los roles por defecto se activan al
 * entrar). Se otorga además {@code CREATE SESSION}.
 *
 * <p><b>Pendiente de certificar en el equipo de 32 GB</b>: {@code IDENTIFIED BY VALUES} no está documentado y el algoritmo
 * del verificador 12c debe validarse contra una instancia real. La vigencia la hace cumplir el runtime (rotación +
 * revocación), como en el modelo de <i>lease</i>.
 */
public final class ProveedorCredencialRuntimeOracle implements ProveedorCredencial {

    /** Oracle guarda los identificadores en MAYÚSCULA; el usuario se genera y compara en mayúscula. */
    static final Pattern NOMBRE = Pattern.compile("GO_RT_[A-Z0-9]{16}");
    private static final Pattern ROL_BASE = Pattern.compile("[A-Za-z_][A-Za-z0-9_$#]{0,29}");

    private final DataSource admin;
    private final Duration ttl;

    public ProveedorCredencialRuntimeOracle(DataSource admin, Duration ttl) {
        this.admin = admin;
        this.ttl = ttl;
    }

    @Override
    public CredencialEfimera obtener(Descriptor descriptor) {
        if (!"ORACLE".equalsIgnoreCase(descriptor.motor())) {
            throw new CredencialRuntimeException("proveedor runtime-owned de Oracle; motor=" + descriptor.motor());
        }
        String rolBase = descriptor.secretoRef();
        if (rolBase == null || !ROL_BASE.matcher(rolBase).matches()) {
            throw new CredencialRuntimeException("rol inválido en secretoRef: " + rolBase);
        }
        String rol = rolBase.toUpperCase(java.util.Locale.ROOT);
        String usuario = SecretoRuntime.usuarioMayuscula("GO_RT_", 16);
        char[] clave = SecretoRuntime.secreto(24);
        Instant expira = Instant.now().plus(ttl);
        String spare4 = VerificadorOracle.spare4(clave);
        try (Connection c = admin.getConnection()) {
            // Oracle hace auto-commit del DDL; si algo falla tras crear el usuario, lo borramos.
            try (Statement s = c.createStatement()) {
                s.executeUpdate("CREATE USER " + usuario + " IDENTIFIED BY VALUES '" + spare4 + "'");
                try {
                    s.executeUpdate("GRANT CREATE SESSION TO " + usuario);
                    s.executeUpdate("GRANT " + rol + " TO " + usuario);
                } catch (SQLException e) {
                    try {
                        s.executeUpdate("DROP USER " + usuario + " CASCADE");
                    } catch (SQLException ignora) {
                        // el borrado best-effort; propagamos el error original
                    }
                    throw e;
                }
            }
            return new CredencialEfimera(usuario, clave, usuario, expira);
        } catch (SQLException e) {
            Arrays.fill(clave, '\0');
            throw new CredencialRuntimeException("no se pudo provisionar el usuario runtime-owned para " + descriptor.destino(), e);
        }
    }
}
