package com.jofrantoba.go.adaptador.transporte;

import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.JedisClientConfig;
import redis.clients.jedis.JedisPooled;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;

/**
 * Borde del canal <b>Valkey</b> (registro de concesiones): construye el {@link JedisPooled}
 * en claro o sobre TLS 1.3 según el {@link ModoTransporte}, sin que
 * {@link com.jofrantoba.go.adaptador.valkey.RegistroConcesionValkey} —que recibe el pool ya
 * construido— cambie una línea (Opción A).
 *
 * <p>En {@link ModoTransporte#TLS} se fija {@code TLSv1.3} exacto y la verificación del SAN
 * (identificación de extremo {@code HTTPS}); la validación de cadena la aporta el
 * {@link SSLContext} que entrega ops (truststore con la CA del servidor). Un truststore que no
 * confíe en el servidor hace fallar la primera operación (fail-closed), no caer a texto claro.
 */
public final class BordeValkey {

    private BordeValkey() {
    }

    private static final int TIMEOUT_MS = 4000;

    /**
     * @param contexto SSLContext con el truststore de confianza; obligatorio en TLS, ignorado en PLANO
     */
    public static JedisPooled crear(String host, int puerto, ModoTransporte modo, SSLContext contexto) {
        HostAndPort destino = new HostAndPort(host, puerto);
        if (modo == ModoTransporte.PLANO) {
            return new JedisPooled(destino, DefaultJedisClientConfig.builder()
                    .connectionTimeoutMillis(TIMEOUT_MS)
                    .socketTimeoutMillis(TIMEOUT_MS)
                    .build());
        }
        if (contexto == null) {
            throw new IllegalArgumentException(
                    "modo TLS para Valkey sin SSLContext: no se puede cifrar sin truststore");
        }
        SSLParameters sp = new SSLParameters();
        sp.setEndpointIdentificationAlgorithm("HTTPS"); // verifica SAN == host
        sp.setProtocols(new String[] {"TLSv1.3"});       // GO-19: TLS 1.3 exacto
        JedisClientConfig cfg = DefaultJedisClientConfig.builder()
                .ssl(true)
                .sslSocketFactory(contexto.getSocketFactory())
                .sslParameters(sp)
                .connectionTimeoutMillis(TIMEOUT_MS)
                .socketTimeoutMillis(TIMEOUT_MS)
                .build();
        return new JedisPooled(destino, cfg);
    }
}
