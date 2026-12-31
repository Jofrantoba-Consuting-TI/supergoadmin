package com.jofrantoba.go.adaptador;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.util.Base64;

/**
 * Genera material TLS de <b>LABORATORIO</b> (autofirmado, {@code CN=localhost}) usando el
 * {@code keytool} del propio JDK — sin dependencias nuevas y <b>sin commitear ninguna llave</b>:
 * todo se escribe en un directorio temporal del test y se descarta al terminar.
 *
 * <p>Produce, para los tres motores:
 * <ul>
 *   <li>{@code server.crt} / {@code server.key}: el par que usa el servidor (PostgreSQL · MySQL).
 *       Al ser autofirmado, {@code server.crt} es a la vez su propia CA raíz, por lo que el
 *       cliente lo usa como {@code sslrootcert} (PostgreSQL, {@code verify-full}).</li>
 *   <li>{@code ca-incorrecta.crt}: una segunda CA autofirmada e <b>independiente</b> que
 *       <b>no</b> firmó al servidor — material para el caso negativo (fail-closed).</li>
 *   <li>{@code truststore.p12} / {@code truststore-incorrecta.p12}: los mismos certos como
 *       <b>truststore PKCS12</b>, porque los drivers de MySQL y SQL Server verifican contra un
 *       almacén Java, no contra un PEM suelto.</li>
 * </ul>
 *
 * <p>No apto para producción: claves de 2048 bits generadas al vuelo, passphrase de laboratorio.
 */
final class CertificadosTlsLab {

    /** Passphrase de laboratorio del keystore temporal (no es un secreto de producción). */
    private static final String PASS_STR = "lab-tls-no-produccion";
    private static final char[] PASS = PASS_STR.toCharArray();

    private CertificadosTlsLab() {
    }

    /** Passphrase de los truststores PKCS12 (laboratorio). */
    static String password() {
        return PASS_STR;
    }

    /** Material TLS generado, por rutas en el directorio temporal del test. */
    record Material(Path serverCrt, Path serverKey, Path caIncorrecta,
                    Path truststore, Path truststoreIncorrecta) {
    }

    static Material generar(Path dir) throws Exception {
        Path p12Bueno = dir.resolve("servidor.p12");
        Path p12Malo = dir.resolve("otra-ca.p12");
        keytool(p12Bueno, "go-tls");
        keytool(p12Malo, "go-tls-otra");

        Path serverCrt = dir.resolve("server.crt");
        Path serverKey = dir.resolve("server.key");
        Path caIncorrecta = dir.resolve("ca-incorrecta.crt");
        Path truststore = dir.resolve("truststore.p12");
        Path truststoreIncorrecta = dir.resolve("truststore-incorrecta.p12");

        KeyStore bueno = cargar(p12Bueno);
        Certificate certBueno = bueno.getCertificate("go-tls");
        escribirPem(serverCrt, "CERTIFICATE", certBueno.getEncoded());
        PrivateKey pk = (PrivateKey) bueno.getKey("go-tls", PASS);
        escribirPem(serverKey, "PRIVATE KEY", pk.getEncoded());
        escribirTruststore(truststore, certBueno);

        KeyStore malo = cargar(p12Malo);
        Certificate certMalo = malo.getCertificate("go-tls-otra");
        escribirPem(caIncorrecta, "CERTIFICATE", certMalo.getEncoded());
        escribirTruststore(truststoreIncorrecta, certMalo);

        return new Material(serverCrt, serverKey, caIncorrecta, truststore, truststoreIncorrecta);
    }

    private static void keytool(Path p12, String alias) throws Exception {
        boolean win = System.getProperty("os.name", "").toLowerCase().contains("win");
        Path bin = Paths.get(System.getProperty("java.home"), "bin", win ? "keytool.exe" : "keytool");
        String pass = new String(PASS);
        Process proc = new ProcessBuilder(
                bin.toString(),
                "-genkeypair", "-alias", alias,
                "-keyalg", "RSA", "-keysize", "2048",
                "-validity", "825",
                "-dname", "CN=localhost,O=GO-LAB",
                "-ext", "san=dns:localhost,ip:127.0.0.1",
                "-ext", "eku=serverAuth", // requerido por la validación estricta (TDS 8.0 / SQL Server)
                "-keystore", p12.toString(),
                "-storetype", "PKCS12",
                "-storepass", pass,
                "-keypass", pass)
                .redirectErrorStream(true)
                .start();
        String salida = new String(proc.getInputStream().readAllBytes());
        int code = proc.waitFor();
        if (code != 0) {
            throw new IllegalStateException("keytool falló (" + code + "): " + salida);
        }
    }

    private static KeyStore cargar(Path p12) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(p12)) {
            ks.load(in, PASS);
        }
        return ks;
    }

    private static void escribirPem(Path destino, String tipo, byte[] der) throws Exception {
        String b64 = Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(der);
        String pem = "-----BEGIN " + tipo + "-----\n" + b64 + "\n-----END " + tipo + "-----\n";
        Files.writeString(destino, pem);
    }

    /** Truststore PKCS12 con una única CA de confianza (para los drivers de MySQL/SQL Server). */
    private static void escribirTruststore(Path destino, Certificate ca) throws Exception {
        KeyStore ts = KeyStore.getInstance("PKCS12");
        ts.load(null, PASS);
        ts.setCertificateEntry("ca", ca);
        try (var out = Files.newOutputStream(destino)) {
            ts.store(out, PASS);
        }
    }
}
