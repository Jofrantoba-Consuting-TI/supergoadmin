package com.jofrantoba.go.adaptador.transporte;

import com.jofrantoba.go.adaptador.openbao.ProveedorCredencialOpenBao;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import java.net.http.HttpClient;
import java.time.Duration;

/**
 * Borde del canal <b>OpenBao</b> (proveedor de credenciales dinámicas): arma el esquema de la
 * URL ({@code http://} o {@code https://}) y el {@link HttpClient} acorde al {@link ModoTransporte},
 * y devuelve un {@link ProveedorCredencialOpenBao} ya cableado. El adaptador no cambia: solo le
 * cambia el {@code baseUrl} y el {@code HttpClient} (Opción A aplicada al borde HTTP↔HTTPS).
 *
 * <p>En {@link ModoTransporte#TLS} el {@link HttpClient} valida la cadena contra el
 * {@link SSLContext} de ops y se restringe a {@code TLSv1.3}; un contexto que no confíe en la CA
 * de OpenBao hace fallar el handshake (fail-closed), no habla en claro.
 */
public final class BordeOpenBao {

    private BordeOpenBao() {
    }

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(4);

    /**
     * @param contexto SSLContext con la CA de OpenBao; obligatorio en TLS, ignorado en PLANO
     * @param requestTimeout tope por petición (fail-closed); {@code null} = sin tope
     */
    public static ProveedorCredencialOpenBao crear(String host, int puerto, String token,
                                                   ModoTransporte modo, SSLContext contexto,
                                                   Duration requestTimeout) {
        String esquema = modo == ModoTransporte.TLS ? "https" : "http";
        String baseUrl = esquema + "://" + host + ":" + puerto;
        return new ProveedorCredencialOpenBao(baseUrl, token, clienteHttp(modo, contexto), requestTimeout);
    }

    /** {@link HttpClient} acorde al modo: con SSLContext + TLS 1.3 en TLS, por defecto en PLANO. */
    public static HttpClient clienteHttp(ModoTransporte modo, SSLContext contexto) {
        if (modo == ModoTransporte.PLANO) {
            return HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
        }
        if (contexto == null) {
            throw new IllegalArgumentException(
                    "modo TLS para OpenBao sin SSLContext: no se puede verificar sin la CA");
        }
        SSLParameters sp = new SSLParameters();
        sp.setProtocols(new String[] {"TLSv1.3"}); // GO-19: TLS 1.3 exacto
        return HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .sslContext(contexto)
                .sslParameters(sp)
                .build();
    }
}
