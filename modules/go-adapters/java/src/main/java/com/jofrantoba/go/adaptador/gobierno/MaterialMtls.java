package com.jofrantoba.go.adaptador.gobierno;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.io.IOException;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.Collection;

/**
 * Identidad criptográfica de un proceso: certificado, clave y CA de confianza en archivos PEM, como los entrega un
 * agente SPIFFE. Los certificados duran poco: si los archivos cambian, las conexiones nuevas usan los nuevos <b>sin reiniciar</b>.
 */
public final class MaterialMtls {

    private static final System.Logger LOG = System.getLogger(MaterialMtls.class.getName());

    private final Path certificado;
    private final Path clave;
    private final Path confianza;
    private final SSLContext contexto;

    private record Actual(String huella, X509ExtendedKeyManager claves, X509ExtendedTrustManager confianza) {
    }

    private volatile Actual actual;
    private volatile long revisado;

    /**
     * @param certificado cadena del proceso, primero la suya
     * @param clave       PKCS#8 sin cifrar; debe poder leerla solo este proceso
     * @param confianza   CA (una o varias) de la otra parte
     */
    public MaterialMtls(Path certificado, Path clave, Path confianza) {
        this.certificado = certificado;
        this.clave = clave;
        this.confianza = confianza;
        try {
            this.actual = leer(huella());
            this.revisado = System.nanoTime();
            this.contexto = SSLContext.getInstance("TLS"); // nosemgrep: java.lang.security.audit.weak-ssl-context.weak-ssl-context -- TLS 1.3 lo fija quien usa el contexto
            contexto.init(new KeyManager[]{new Claves()}, new TrustManager[]{new Confianza()}, null);
            // Una sesión TLS reanudada conserva el certificado con que empezó: ni una renovación ni el retiro de una CA se notarían.
            contexto.getClientSessionContext().setSessionTimeout(1);
            contexto.getServerSessionContext().setSessionTimeout(1);
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalArgumentException("identidad mTLS no válida", e);
        }
    }

    public SSLContext contexto() {
        return contexto;
    }

    private Actual vigente() {
        if (System.nanoTime() - revisado > 1_000_000_000L) {
            synchronized (this) {
                try {
                    String h = huella();
                    if (!h.equals(actual.huella)) {
                        actual = leer(h);
                    }
                } catch (IOException | GeneralSecurityException e) { // a medio escribir: se sigue con la anterior
                    LOG.log(System.Logger.Level.WARNING, "no se pudo releer la identidad mTLS", e);
                }
                revisado = System.nanoTime();
            }
        }
        return actual;
    }

    private String huella() throws IOException {
        return Files.getLastModifiedTime(certificado) + "|" + Files.getLastModifiedTime(clave) + "|" + Files.getLastModifiedTime(confianza);
    }

    private Actual leer(String huella) throws IOException, GeneralSecurityException {
        char[] vacia = new char[0];
        KeyStore propias = KeyStore.getInstance("PKCS12");
        propias.load(null, null);
        Certificate[] cadena = certificados(certificado).toArray(Certificate[]::new);
        PrivateKey privada = privada(Files.readString(clave));
        propias.setKeyEntry("yo", privada, vacia, cadena);
        KeyManagerFactory kmf = KeyManagerFactory.getInstance("SunX509");
        kmf.init(propias, vacia);
        KeyStore cas = KeyStore.getInstance("PKCS12");
        cas.load(null, null);
        int i = 0;
        for (Certificate c : certificados(confianza)) {
            cas.setCertificateEntry("ca" + i++, c);
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance("PKIX");
        tmf.init(cas);
        return new Actual(huella, (X509ExtendedKeyManager) kmf.getKeyManagers()[0],
                (X509ExtendedTrustManager) tmf.getTrustManagers()[0]);
    }

    private static Collection<? extends Certificate> certificados(Path pem) throws IOException, CertificateException {
        try (var in = Files.newInputStream(pem)) {
            Collection<? extends Certificate> c = CertificateFactory.getInstance("X.509").generateCertificates(in);
            if (c.isEmpty()) {
                throw new CertificateException("no hay certificados en " + pem.getFileName());
            }
            return c;
        }
    }

    private static PrivateKey privada(String pem) throws GeneralSecurityException {
        int a = pem.indexOf("-----BEGIN PRIVATE KEY-----");
        int b = pem.indexOf("-----END PRIVATE KEY-----");
        if (a < 0 || b < a) {
            throw new InvalidKeySpecException("la clave debe ser PKCS#8 sin cifrar");
        }
        var spec = new PKCS8EncodedKeySpec(Base64.getMimeDecoder().decode(pem.substring(a + 27, b)));
        try {
            return KeyFactory.getInstance("EC").generatePrivate(spec);
        } catch (InvalidKeySpecException e) {
            return KeyFactory.getInstance("RSA").generatePrivate(spec);
        }
    }

    private final class Claves extends X509ExtendedKeyManager {
        @Override public String[] getClientAliases(String t, Principal[] i) { return vigente().claves.getClientAliases(t, i); }
        @Override public String chooseClientAlias(String[] t, Principal[] i, Socket s) { return vigente().claves.chooseClientAlias(t, i, s); }
        @Override public String chooseEngineClientAlias(String[] t, Principal[] i, SSLEngine e) { return vigente().claves.chooseEngineClientAlias(t, i, e); }
        @Override public String[] getServerAliases(String t, Principal[] i) { return vigente().claves.getServerAliases(t, i); }
        @Override public String chooseServerAlias(String t, Principal[] i, Socket s) { return vigente().claves.chooseServerAlias(t, i, s); }
        @Override public String chooseEngineServerAlias(String t, Principal[] i, SSLEngine e) { return vigente().claves.chooseEngineServerAlias(t, i, e); }
        @Override public X509Certificate[] getCertificateChain(String a) { return vigente().claves.getCertificateChain(a); }
        @Override public PrivateKey getPrivateKey(String a) { return vigente().claves.getPrivateKey(a); }
    }

    private final class Confianza extends X509ExtendedTrustManager {
        @Override public void checkClientTrusted(X509Certificate[] c, String a) throws CertificateException { vigente().confianza.checkClientTrusted(c, a); }
        @Override public void checkServerTrusted(X509Certificate[] c, String a) throws CertificateException { vigente().confianza.checkServerTrusted(c, a); }
        @Override public void checkClientTrusted(X509Certificate[] c, String a, Socket s) throws CertificateException { vigente().confianza.checkClientTrusted(c, a, s); }
        @Override public void checkServerTrusted(X509Certificate[] c, String a, Socket s) throws CertificateException { vigente().confianza.checkServerTrusted(c, a, s); }
        @Override public void checkClientTrusted(X509Certificate[] c, String a, SSLEngine e) throws CertificateException { vigente().confianza.checkClientTrusted(c, a, e); }
        @Override public void checkServerTrusted(X509Certificate[] c, String a, SSLEngine e) throws CertificateException { vigente().confianza.checkServerTrusted(c, a, e); }
        @Override public X509Certificate[] getAcceptedIssuers() { return vigente().confianza.getAcceptedIssuers(); }
    }
}
