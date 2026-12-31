package com.jofrantoba.go.adaptador.transporte;

/**
 * Borde del canal de BD: añade (o no) los parámetros TLS a la URL JDBC <b>pelada</b> según el
 * {@link ModoTransporte}, sin que el núcleo, {@code PlanConexion} ni el {@code Descriptor} lo
 * sepan (Opción A). Es el punto único donde el endurecimiento GO-19 se aplica al transporte de BD,
 * y por tanto el único que hay que tocar para activar/desactivar TLS por empresa.
 *
 * <p>Los parámetros por motor replican exactamente lo verificado contra infraestructura real:
 * <ul>
 *   <li><b>PostgreSQL</b>: {@code ssl=true&sslmode=verify-full&sslrootcert=<CA.pem>}.</li>
 *   <li><b>MySQL</b>: {@code sslMode=VERIFY_IDENTITY} + truststore PKCS12.</li>
 *   <li><b>SQL Server</b>: {@code encrypt=strict} (TDS 8.0) + truststore + {@code hostNameInCertificate}.</li>
 * </ul>
 * La exactitud de TLS 1.3 la impone el servidor (p.ej. {@code ssl_min_protocol_version=TLSv1.3}).
 *
 * <p>En {@link ModoTransporte#PLANO} el TLS se <b>desactiva explícitamente</b> por motor
 * ({@code sslmode=disable} · {@code sslMode=DISABLED} · {@code encrypt=false;trustServerCertificate=true}),
 * no se deja al azar
 * del driver: varios drivers cifran de forma oportunista o incluso exigen TLS por defecto (el de
 * SQL Server hace {@code encrypt=true}), lo que haría fallar la integración de una empresa cuya
 * infraestructura aún no está bajo TLS. "Desactivarlo" significa apagarlo de verdad.
 */
public final class BordeBd {

    private BordeBd() {
    }

    /** Modo seguro (verify-full / VERIFY_IDENTITY / encrypt=strict). */
    private static final String SSLMODE_PG = "verify-full";
    private static final String SSLMODE_MYSQL = "VERIFY_IDENTITY";

    /**
     * Devuelve la URL JDBC endurecida: si {@code modo == PLANO}, la URL base sin tocar; si
     * {@code modo == TLS}, la base con los parámetros TLS del motor. En TLS, {@code material}
     * es obligatorio (nacemos seguros: no hay TLS silenciosamente sin material).
     *
     * @param motor   POSTGRESQL | MYSQL | SQLSERVER (como en {@code Descriptor.motor()})
     * @param urlBase URL JDBC pelada (p.ej. {@code PlanConexion.jdbcUrl()})
     */
    public static String urlConTransporte(String motor, String urlBase,
                                          ModoTransporte modo, MaterialTlsBd material) {
        if (modo == ModoTransporte.PLANO) {
            return switch (motor) {
                case "POSTGRESQL" -> urlBase + "?sslmode=disable";
                case "MYSQL" -> urlBase + "?sslMode=DISABLED";
                // SQL Server cifra SIEMPRE el paquete de login; con encrypt=false el driver aún
                // validaría ese cert salvo trustServerCertificate=true. Una empresa sin infra TLS usa
                // un cert autofirmado, así que en PLANO se confía para poder conectar sin verificación.
                case "SQLSERVER" -> urlBase + ";encrypt=false;trustServerCertificate=true";
                // Oracle thin usa TCP en claro por defecto; la URL base ya es plana.
                case "ORACLE" -> urlBase;
                default -> throw new IllegalArgumentException("motor no soportado: " + motor);
            };
        }
        if (material == null) {
            throw new IllegalArgumentException(
                    "modo TLS para " + motor + " sin MaterialTlsBd: no se puede cifrar sin CA/truststore");
        }
        return switch (motor) {
            case "POSTGRESQL" -> urlBase
                    + "?ssl=true&sslmode=" + SSLMODE_PG
                    + "&sslrootcert=" + exige(material.caPemPostgres(), "CA PEM (PostgreSQL)");
            case "MYSQL" -> urlBase
                    + "?sslMode=" + SSLMODE_MYSQL
                    + "&trustCertificateKeyStoreType=PKCS12"
                    + "&trustCertificateKeyStoreUrl=file:" + exige(material.truststoreP12(), "truststore (MySQL)")
                    + "&trustCertificateKeyStorePassword=" + material.passwordTruststore();
            case "SQLSERVER" -> urlBase
                    + ";encrypt=strict"
                    + ";trustStoreType=PKCS12"
                    + ";trustStore=" + exige(material.truststoreP12(), "truststore (SQL Server)")
                    + ";trustStorePassword=" + material.passwordTruststore()
                    + ";hostNameInCertificate=" + material.hostNameInCertificate();
            // Oracle: TLS = protocolo TCPS. El material de confianza (wallet/truststore) lo aporta ops
            // por propiedades/sistema (javax.net.ssl.trustStore, oracle.net.ssl_server_dn_match), no por
            // la URL (ADR-014; cierre final pendiente del spike SPK-03/H11).
            case "ORACLE" -> urlBase.replace("@//", "@tcps://");
            default -> throw new IllegalArgumentException("motor no soportado para TLS: " + motor);
        };
    }

    private static String exige(java.nio.file.Path p, String que) {
        if (p == null) {
            throw new IllegalArgumentException("modo TLS sin " + que);
        }
        return p.toAbsolutePath().toString();
    }
}
