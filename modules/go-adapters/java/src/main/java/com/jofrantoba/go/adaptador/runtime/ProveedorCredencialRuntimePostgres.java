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
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import java.security.SecureRandom;

/**
 * Proveedor de credenciales <b>propiedad del runtime</b> (P0-04, perfil <i>runtime-owned</i>) para PostgreSQL. El runtime
 * <b>genera la contraseña</b> con un CSPRNG, calcula su verificador SCRAM-SHA-256 y crea el rol con
 * {@code CREATE ROLE ... PASSWORD '<verificador>'}: la contraseña en claro <b>no</b> viaja al motor, ni a sus logs, ni al
 * plano de control, ni a OpenBao. Solo la conoce este proceso, el tiempo de abrir el pool, en un {@code char[]} que se borra.
 *
 * <p>Implementa el mismo SPI {@link ProveedorCredencial} que {@code ProveedorCredencialOpenBao} (perfil <i>external-broker</i>,
 * de transición): el host elige el perfil sin tocar el SDK ni Process. Primer motor certificado: PostgreSQL.
 *
 * <p>La conexión de aprovisionamiento ({@code admin}) es un principal privilegiado y acotado (CREATEROLE), parte del
 * modelo de confianza; en producción se autentica por <b>certificado/identidad nativa</b>, nunca con una contraseña
 * administrativa estática en código. {@link Descriptor#secretoRef()} nombra el <b>rol de grupo</b> cuyos privilegios
 * hereda la credencial emitida (el perfil de acceso ya resuelto).
 */
public final class ProveedorCredencialRuntimePostgres implements ProveedorCredencial {

    private static final SecureRandom RNG = new SecureRandom();
    private static final char[] ALFABETO = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789".toCharArray();
    /** Lo que este proveedor crea; el revocador solo borra lo que case con esto (nunca un rol ajeno). */
    static final Pattern NOMBRE = Pattern.compile("go_rt_[a-z0-9]{16}");
    private static final Pattern ROL_BASE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");

    /** No se pudo provisionar o revocar una credencial runtime-owned. */
    public static final class CredencialRuntimeException extends RuntimeException {
        public CredencialRuntimeException(String mensaje, Throwable causa) {
            super(mensaje, causa);
        }

        public CredencialRuntimeException(String mensaje) {
            super(mensaje);
        }
    }

    private final DataSource admin;
    private final Duration ttl;
    private final int limiteConexiones;

    public ProveedorCredencialRuntimePostgres(DataSource admin, Duration ttl, int limiteConexiones) {
        this.admin = admin;
        this.ttl = ttl;
        this.limiteConexiones = limiteConexiones;
    }

    @Override
    public CredencialEfimera obtener(Descriptor descriptor) {
        if (!"POSTGRESQL".equalsIgnoreCase(descriptor.motor())) {
            throw new CredencialRuntimeException("runtime-owned certificado solo para PostgreSQL; motor=" + descriptor.motor());
        }
        String rolBase = descriptor.secretoRef();
        if (rolBase == null || !ROL_BASE.matcher(rolBase).matches()) {
            throw new CredencialRuntimeException("rol de grupo inválido en secretoRef: " + rolBase);
        }
        String usuario = "go_rt_" + aleatorio(ALFABETO, 16).toString().toLowerCase(java.util.Locale.ROOT);
        char[] clave = secreto(24);
        Instant expira = Instant.now().plus(ttl);
        String hasta = OffsetDateTime.ofInstant(expira, ZoneOffset.UTC).toString();
        try {
            String verificador = VerificadorScramSha256.de(clave); // no borra 'clave': la devolvemos al llamador
            try (Connection c = admin.getConnection()) {
                c.setAutoCommit(false);
                try (Statement s = c.createStatement()) {
                    // El motor y sus logs ven el VERIFICADOR, jamás la contraseña en claro.
                    s.executeUpdate("CREATE ROLE \"" + usuario + "\" LOGIN PASSWORD '" + verificador
                            + "' VALID UNTIL '" + hasta + "' CONNECTION LIMIT " + limiteConexiones);
                    s.executeUpdate("GRANT \"" + rolBase + "\" TO \"" + usuario + "\"");
                    c.commit();
                } catch (SQLException e) {
                    c.rollback();
                    throw e;
                }
            }
            // leaseId = el propio usuario: el runtime posee el identificador y lo usa para revocar.
            return new CredencialEfimera(usuario, clave, usuario, expira);
        } catch (SQLException e) {
            Arrays.fill(clave, '\0');
            throw new CredencialRuntimeException("no se pudo provisionar el rol runtime-owned para " + descriptor.destino(), e);
        }
    }

    @Override
    public List<String> problemasProduccion() {
        return List.of(); // el principal de aprovisionamiento lo audita y acota el host
    }

    private static char[] secreto(int largo) {
        char[] s = new char[largo];
        for (int i = 0; i < largo; i++) {
            s[i] = ALFABETO[RNG.nextInt(ALFABETO.length)];
        }
        return s;
    }

    private static StringBuilder aleatorio(char[] alfabeto, int largo) {
        StringBuilder b = new StringBuilder(largo);
        for (int i = 0; i < largo; i++) {
            b.append(alfabeto[RNG.nextInt(alfabeto.length)]);
        }
        return b;
    }
}
