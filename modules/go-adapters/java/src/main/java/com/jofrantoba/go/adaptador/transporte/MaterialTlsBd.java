package com.jofrantoba.go.adaptador.transporte;

import java.nio.file.Path;
import java.util.Objects;

/**
 * Material TLS que <b>ops</b> aporta para cifrar el canal a la BD. No vive en el contrato
 * ni en el {@link com.jofrantoba.go.contracts.dto.Descriptor}: es insumo de despliegue que el
 * borde ({@link BordeBd}) consume para construir la URL JDBC endurecida (Opción A).
 *
 * <p>Cada motor verifica la cadena a su manera, así que el material cubre las dos formas:
 * <ul>
 *   <li><b>PostgreSQL</b>: un PEM con la CA raíz ({@code sslrootcert}, {@code sslmode=verify-full}).</li>
 *   <li><b>MySQL / SQL Server</b>: un truststore <b>PKCS12</b> con su contraseña
 *       ({@code VERIFY_IDENTITY} / {@code encrypt=strict}).</li>
 * </ul>
 *
 * <p>Solo es necesario el campo del motor en uso; los demás pueden ser {@code null}. Para
 * SQL Server, {@code hostNameInCertificate} es el nombre que debe aparecer en el SAN del
 * certificado del servidor (verificación estricta TDS 8.0).
 *
 * @param caPemPostgres        ruta al PEM de la CA raíz (PostgreSQL)
 * @param truststoreP12        ruta al truststore PKCS12 (MySQL / SQL Server)
 * @param passwordTruststore   contraseña del truststore PKCS12
 * @param hostNameInCertificate nombre esperado en el certificado del servidor (SQL Server)
 */
public record MaterialTlsBd(
        Path caPemPostgres,
        Path truststoreP12,
        String passwordTruststore,
        String hostNameInCertificate) {

    /** Material para PostgreSQL por {@code verify-full}: basta la CA raíz en PEM. */
    public static MaterialTlsBd postgres(Path caPem) {
        return new MaterialTlsBd(Objects.requireNonNull(caPem, "CA PEM de PostgreSQL"), null, null, null);
    }

    /** Material para MySQL por {@code VERIFY_IDENTITY}: truststore PKCS12 + contraseña. */
    public static MaterialTlsBd mysql(Path truststoreP12, String password) {
        return new MaterialTlsBd(null,
                Objects.requireNonNull(truststoreP12, "truststore PKCS12 de MySQL"),
                Objects.requireNonNull(password, "contraseña del truststore"), null);
    }

    /** Material para SQL Server por {@code encrypt=strict}: truststore PKCS12 + host esperado en el cert. */
    public static MaterialTlsBd sqlServer(Path truststoreP12, String password, String hostNameInCertificate) {
        return new MaterialTlsBd(null,
                Objects.requireNonNull(truststoreP12, "truststore PKCS12 de SQL Server"),
                Objects.requireNonNull(password, "contraseña del truststore"),
                Objects.requireNonNull(hostNameInCertificate, "hostNameInCertificate de SQL Server"));
    }
}
