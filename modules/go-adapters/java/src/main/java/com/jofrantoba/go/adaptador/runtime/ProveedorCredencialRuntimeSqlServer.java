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
 * Proveedor de credenciales <b>propiedad del runtime</b> (P0-04, perfil <i>runtime-owned</i>) para <b>SQL Server</b>. El
 * runtime genera la contraseña con un CSPRNG, calcula su verificador (SHA-512 con sal) y crea el login con
 * {@code CREATE LOGIN ... WITH PASSWORD = 0x<verificador> HASHED}: la contraseña en claro <b>no</b> viaja al motor, ni a
 * sus logs, ni al plano de control, ni a OpenBao. Ver {@link VerificadorLoginSqlServer}.
 *
 * <p>Un login es de servidor, pero el usuario y su rol viven en la base ({@link Descriptor#baseDatos()}); por eso el
 * {@code leaseId} codifica <b>base + usuario</b>, para que {@link RevocadorCredencialRuntimeSqlServer} borre el usuario en
 * su base y luego el login. {@link Descriptor#secretoRef()} nombra el <b>rol de base</b> cuyos privilegios hereda.
 *
 * <p><b>Límite:</b> SQL Server no caduca logins por instante; la vigencia la hace cumplir el runtime (rotación +
 * revocación), igual que el modelo de <i>lease</i>.
 */
public final class ProveedorCredencialRuntimeSqlServer implements ProveedorCredencial {

    /** Separador base⟂usuario dentro del leaseId (no aparece en identificadores SQL). */
    static final char SEP = '\u001f';
    static final Pattern NOMBRE = Pattern.compile("go_rt_[a-z0-9]{16}");
    private static final Pattern ROL_BASE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");
    private static final Pattern BASE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,127}");

    private final DataSource admin;
    private final Duration ttl;

    public ProveedorCredencialRuntimeSqlServer(DataSource admin, Duration ttl) {
        this.admin = admin;
        this.ttl = ttl;
    }

    @Override
    public CredencialEfimera obtener(Descriptor descriptor) {
        if (!"SQLSERVER".equalsIgnoreCase(descriptor.motor())) {
            throw new CredencialRuntimeException("proveedor runtime-owned de SQL Server; motor=" + descriptor.motor());
        }
        String rolBase = descriptor.secretoRef();
        if (rolBase == null || !ROL_BASE.matcher(rolBase).matches()) {
            throw new CredencialRuntimeException("rol de base inválido en secretoRef: " + rolBase);
        }
        String base = descriptor.baseDatos();
        if (base == null || !BASE.matcher(base).matches()) {
            throw new CredencialRuntimeException("nombre de base inválido: " + base);
        }
        String usuario = SecretoRuntime.usuarioMinuscula("go_rt_", 16);
        char[] clave = SecretoRuntime.secreto(24);
        Instant expira = Instant.now().plus(ttl);
        String hex = VerificadorLoginSqlServer.hex(clave);
        try (Connection c = admin.getConnection()) {
            String previa = c.getCatalog();
            try (Statement s = c.createStatement()) {
                // El motor ve el VERIFICADOR, jamás la contraseña en claro. HASHED: ya viene calculado.
                s.executeUpdate("CREATE LOGIN [" + usuario + "] WITH PASSWORD = 0x" + hex + " HASHED, CHECK_POLICY = OFF");
                try {
                    c.setCatalog(base);
                    s.executeUpdate("CREATE USER [" + usuario + "] FOR LOGIN [" + usuario + "]");
                    s.executeUpdate("ALTER ROLE [" + rolBase + "] ADD MEMBER [" + usuario + "]");
                } catch (SQLException e) {
                    limpiarParcial(c, base, usuario);
                    throw e;
                } finally {
                    c.setCatalog(previa);
                }
            }
            return new CredencialEfimera(usuario, clave, base + SEP + usuario, expira);
        } catch (SQLException e) {
            Arrays.fill(clave, '\0');
            throw new CredencialRuntimeException("no se pudo provisionar el login runtime-owned para " + descriptor.destino(), e);
        }
    }

    private static void limpiarParcial(Connection c, String base, String usuario) {
        try {
            c.setCatalog(base);
            try (Statement s = c.createStatement()) {
                s.executeUpdate("DROP USER IF EXISTS [" + usuario + "]"); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- DDL con identificador generado por el runtime o validado por patron; el motor no admite parametros en DDL
            }
        } catch (SQLException ignora) {
            // el borrado del login cubre el resto
        }
        try {
            c.setCatalog("master");
            try (Statement s = c.createStatement()) {
                s.executeUpdate("IF EXISTS (SELECT 1 FROM sys.server_principals WHERE name = N'" + usuario + "') DROP LOGIN [" + usuario + "]"); // nosemgrep: java.lang.security.audit.formatted-sql-string.formatted-sql-string -- DDL con identificador generado por el runtime o validado por patron; el motor no admite parametros en DDL
            }
        } catch (SQLException ignora) {
            // nada más que hacer
        }
    }
}
