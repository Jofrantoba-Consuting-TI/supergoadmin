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
 * Proveedor de credenciales <b>propiedad del runtime</b> (P0-04, perfil <i>runtime-owned</i>) para <b>MySQL 8</b>. El
 * runtime genera la contraseña con un CSPRNG, calcula su verificador {@code caching_sha2_password} y crea el usuario con
 * {@code CREATE USER ... IDENTIFIED WITH caching_sha2_password AS 0x<verificador>}: la contraseña en claro <b>no</b> viaja
 * al motor, ni a sus logs, ni al plano de control, ni a OpenBao. Ver {@link VerificadorCachingSha2}.
 *
 * <p>Mismo SPI {@link ProveedorCredencial} que PostgreSQL: el host elige el perfil sin tocar el SDK ni Process.
 * {@link Descriptor#secretoRef()} nombra el <b>rol</b> (MySQL 8) cuyos privilegios hereda la credencial; se activa con
 * {@code SET DEFAULT ROLE}. La conexión {@code admin} es un principal acotado (CREATE USER, ROLE_ADMIN).
 *
 * <p><b>Límite:</b> MySQL no tiene caducidad de cuenta por instante como el {@code VALID UNTIL} de PostgreSQL; la vigencia
 * ({@link CredencialEfimera#expiraEn()}) la hace cumplir el runtime (rotación + {@link RevocadorCredencialRuntimeMysql}),
 * igual que el modelo de <i>lease</i>. El {@code MAX_USER_CONNECTIONS} sí acota las conexiones simultáneas en el motor.
 */
public final class ProveedorCredencialRuntimeMysql implements ProveedorCredencial {

    /** Lo que este proveedor crea; el revocador solo borra lo que case con esto. */
    static final Pattern NOMBRE = Pattern.compile("go_rt_[a-z0-9]{16}");
    private static final Pattern ROL_BASE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");

    private final DataSource admin;
    private final Duration ttl;
    private final int limiteConexiones;

    public ProveedorCredencialRuntimeMysql(DataSource admin, Duration ttl, int limiteConexiones) {
        this.admin = admin;
        this.ttl = ttl;
        this.limiteConexiones = limiteConexiones;
    }

    @Override
    public CredencialEfimera obtener(Descriptor descriptor) {
        if (!"MYSQL".equalsIgnoreCase(descriptor.motor())) {
            throw new CredencialRuntimeException("proveedor runtime-owned de MySQL; motor=" + descriptor.motor());
        }
        String rolBase = descriptor.secretoRef();
        if (rolBase == null || !ROL_BASE.matcher(rolBase).matches()) {
            throw new CredencialRuntimeException("rol de grupo inválido en secretoRef: " + rolBase);
        }
        String usuario = SecretoRuntime.usuarioMinuscula("go_rt_", 16);
        char[] clave = SecretoRuntime.secreto(24);
        Instant expira = Instant.now().plus(ttl);
        String hex = VerificadorCachingSha2.hex(clave, VerificadorCachingSha2.sal());
        try (Connection c = admin.getConnection()) {
            // MySQL hace auto-commit del DDL; si algo falla después de crear el usuario, lo borramos.
            try (Statement s = c.createStatement()) {
                s.executeUpdate("CREATE USER '" + usuario + "'@'%' IDENTIFIED WITH caching_sha2_password AS 0x" + hex
                        + " WITH MAX_USER_CONNECTIONS " + limiteConexiones);
                try {
                    s.executeUpdate("GRANT '" + rolBase + "' TO '" + usuario + "'@'%'");
                    s.executeUpdate("SET DEFAULT ROLE ALL TO '" + usuario + "'@'%'");
                } catch (SQLException e) {
                    s.executeUpdate("DROP USER IF EXISTS '" + usuario + "'@'%'");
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
