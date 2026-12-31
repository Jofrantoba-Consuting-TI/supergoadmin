package com.jofrantoba.go.gobierno;

import com.jofrantoba.go.adaptador.gobierno.MaterialMtls;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Key;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/** CA y certificados de laboratorio con el keytool del JDK, como los que emitiría SPIRE. Nada se guarda en el repositorio. */
final class Certificados {

    private static final String CLAVE = "laboratorio";
    private final Path dir;
    private final String ca;

    Certificados(Path dir, String ca) throws Exception {
        this.dir = Files.createDirectories(dir);
        this.ca = ca;
        keytool("-genkeypair", "-alias", ca, "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "30", "-dname", "CN=" + ca,
                "-ext", "bc:c", "-keystore", almacen(ca));
        pem(ca, ca);
    }

    private String almacen(String n) {
        return dir.resolve(n + ".p12").toString();
    }

    /** @param san por ejemplo {@code uri:spiffe://…} o {@code dns:localhost} */
    MaterialMtls emitir(String nombre, String san) throws Exception {
        Files.deleteIfExists(Path.of(almacen(nombre)));
        keytool("-genkeypair", "-alias", nombre, "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=" + nombre, "-keystore", almacen(nombre));
        keytool("-certreq", "-alias", nombre, "-keystore", almacen(nombre), "-file", dir.resolve(nombre + ".csr").toString());
        keytool("-gencert", "-alias", ca, "-keystore", almacen(ca), "-infile", dir.resolve(nombre + ".csr").toString(),
                "-outfile", dir.resolve(nombre + ".crt").toString(), "-rfc", "-validity", "2", "-ext", "san=" + san);
        pem(nombre, nombre);
        return new MaterialMtls(dir.resolve(nombre + ".crt"), dir.resolve(nombre + ".key"), dir.resolve(ca + ".crt"));
    }

    private void pem(String nombre, String alias) throws Exception {
        KeyStore k = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(Path.of(almacen(nombre)))) {
            k.load(in, CLAVE.toCharArray());
        }
        Key clave = k.getKey(alias, CLAVE.toCharArray());
        escribir(nombre + ".key", "PRIVATE KEY", clave.getEncoded());
        if (nombre.equals(ca)) {
            Certificate c = k.getCertificate(alias);
            escribir(nombre + ".crt", "CERTIFICATE", c.getEncoded());
        }
    }

    private void escribir(String archivo, String tipo, byte[] der) throws Exception {
        Files.writeString(dir.resolve(archivo), "-----BEGIN " + tipo + "-----\n"
                + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(der) + "\n-----END " + tipo + "-----\n");
    }

    private static void keytool(String... args) throws Exception {
        List<String> l = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "keytool").toString()));
        l.addAll(List.of(args));
        l.addAll(List.of("-storetype", "PKCS12", "-storepass", CLAVE));
        Process p = new ProcessBuilder(l).redirectErrorStream(true).start();
        String salida = new String(p.getInputStream().readAllBytes());
        if (p.waitFor() != 0) {
            throw new IllegalStateException(salida);
        }
    }
}
