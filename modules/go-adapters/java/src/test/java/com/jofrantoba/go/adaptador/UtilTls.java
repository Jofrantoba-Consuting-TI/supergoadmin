package com.jofrantoba.go.adaptador;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;

/**
 * Utilidades TLS de prueba: construir truststores (PKCS12 o PEM), un {@link SSLContext} que
 * confía solo en ellos, y un handshake directo que verifica versión y cadena contra un puerto
 * <b>TLS-first</b> (Valkey, OpenBao). Sin dependencias nuevas.
 */
final class UtilTls {

    private UtilTls() {
    }

    static KeyStore truststorePkcs12(Path p12, char[] pass) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(p12)) {
            ks.load(in, pass);
        }
        return ks;
    }

    /** Truststore con una única CA de confianza leída de un PEM (p.ej. la CA que OpenBao autogenera). */
    static KeyStore truststorePem(Path pem) throws Exception {
        X509Certificate ca;
        try (InputStream in = Files.newInputStream(pem)) {
            ca = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setCertificateEntry("ca", ca);
        return ks;
    }

    /** Truststore vacío: no confía en nada → cualquier cert de servidor es rechazado (fail-closed). */
    static KeyStore truststoreVacio() throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        return ks;
    }

    static SSLContext contexto(KeyStore truststore) throws Exception {
        TrustManagerFactory tmf =
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(truststore);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    /**
     * Handshake directo restringido a TLS 1.3 con identificación de extremo (verifica la cadena y
     * el SAN contra {@code host}). Solo válido en puertos TLS-first. Devuelve el protocolo negociado.
     */
    static String handshakeTls13(String host, int port, SSLContext ctx) throws Exception {
        try (SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket()) {
            s.connect(new InetSocketAddress(host, port), 15_000);
            s.setEnabledProtocols(new String[] {"TLSv1.3"});
            SSLParameters p = s.getSSLParameters();
            p.setEndpointIdentificationAlgorithm("HTTPS");
            s.setSSLParameters(p);
            s.startHandshake();
            return s.getSession().getProtocol();
        }
    }
}
