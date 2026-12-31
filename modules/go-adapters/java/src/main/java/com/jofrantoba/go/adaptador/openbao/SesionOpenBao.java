package com.jofrantoba.go.adaptador.openbao;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jofrantoba.go.adaptador.gobierno.MaterialMtls;
import com.jofrantoba.go.adaptador.openbao.ProveedorCredencialOpenBao.CredencialOpenBaoException;
import com.jofrantoba.go.adaptador.transporte.BordeOpenBao;
import com.jofrantoba.go.adaptador.transporte.ModoTransporte;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Entrada a OpenBao con el <b>certificado</b> de la aplicación, sin token fijo: OpenBao comprueba quién es y solo le da
 * lo suyo. Se comparte entre {@link ProveedorCredencialOpenBao} y {@link RevocadorCredencialOpenBao}.
 *
 * <p>Al vencer un token, OpenBao <b>borra los usuarios de BD que creó</b>. Por eso cada token se usa solo durante la
 * primera mitad de su vida, y ninguna credencial se declara vigente más allá de él.
 */
public final class SesionOpenBao {

    private static final ObjectMapper JSON = new ObjectMapper();

    record Token(String valor, String base, Instant obtenido, Instant expira) {
        static Token fijo(String valor, String base) {
            return new Token(valor, base, Instant.MIN, Instant.MAX);
        }
    }

    private final List<String> bases;
    private int base; // la última que respondió
    private final MaterialMtls identidad;
    private final String rol;
    private final Duration espera;
    private final HttpClient http;
    private Token actual;

    /**
     * @param base   por ejemplo {@code https://openbao:8200}
     * @param rol    el de {@code auth/cert} de esta aplicación, por ejemplo {@code prod.tiendapay.pagos-api}
     * @param espera por petición
     */
    public SesionOpenBao(URI base, MaterialMtls identidad, String rol, Duration espera) {
        this(List.of(base), identidad, rol, espera);
    }

    /** @param bases los nodos del clúster: si uno no responde, se sigue con el siguiente */
    public SesionOpenBao(List<URI> bases, MaterialMtls identidad, String rol, Duration espera) {
        if (bases.isEmpty() || !bases.stream().allMatch(b -> "https".equalsIgnoreCase(b.getScheme()))) {
            throw new IllegalArgumentException("con certificado, OpenBao se consulta por https");
        }
        this.bases = bases.stream().map(b -> b.toString().replaceAll("/+$", "")).toList();
        this.identidad = identidad;
        this.rol = rol;
        this.espera = espera;
        this.http = cliente();
    }

    private HttpClient cliente() {
        return BordeOpenBao.clienteHttp(ModoTransporte.TLS, identidad.contexto());
    }

    HttpClient http() {
        return http;
    }

    Duration espera() {
        return espera;
    }

    /**
     * Hace {@code pedido} con un token vigente. Si OpenBao lo rechaza ({@code null}), quizá porque un administrador anuló el
     * token, repite una vez con otro. Si el nodo no responde, sigue con los demás.
     */
    <T> T con(Function<Token, T> pedido) {
        CredencialOpenBaoException fallo = null;
        for (int i = 0; i < bases.size(); i++) {
            Token t = null;
            try {
                t = token();
                T r = pedido.apply(t);
                return r == null && descartar(t) ? pedido.apply(token()) : r;
            } catch (CredencialOpenBaoException e) {
                if (!(e.getCause() instanceof IOException)) {
                    throw e;
                }
                fallo = e;
                siguiente(t);
            }
        }
        throw fallo;
    }

    /** El token sirve en cualquier nodo: solo cambia a cuál se le pregunta. */
    private synchronized void siguiente(Token t) {
        if (t == null || actual == null || t.base.equals(actual.base)) { // si otro hilo ya cambió, no se cambia dos veces
            base = (base + 1) % bases.size();
            if (actual != null) {
                actual = new Token(actual.valor, bases.get(base), actual.obtenido, actual.expira);
            }
        }
    }

    private synchronized Token token() {
        if (actual == null || Instant.now().isAfter(actual.obtenido.plus(Duration.between(actual.obtenido, actual.expira).dividedBy(2)))) {
            actual = entrar();
        }
        return actual;
    }

    /** OpenBao rechazó {@code t}: pudo ser anulado. @return si vale la pena repetir con otro */
    private synchronized boolean descartar(Token t) {
        if (t.obtenido.isAfter(Instant.now().minusSeconds(5))) {
            return false; // recién obtenido: el rechazo es por permisos
        }
        if (actual != null && t.valor.equals(actual.valor)) {
            actual = null;
        }
        return true;
    }

    private Token entrar() {
        Instant antes = Instant.now();
        // Un cliente nuevo por entrada: una conexión reutilizada presentaría el certificado con que se abrió, quizá ya vencido.
        try (HttpClient h = cliente()) {
            HttpResponse<String> r = h.send(HttpRequest.newBuilder(URI.create(bases.get(base) + "/v1/auth/cert/login")).timeout(espera)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(Map.of("name", rol)))).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() >= 500) {
                throw new IOException("OpenBao respondió " + r.statusCode());
            }
            if (r.statusCode() != 200) {
                throw new CredencialOpenBaoException("OpenBao no aceptó el certificado de la aplicación para '" + rol + "' (" + r.statusCode() + ")");
            }
            JsonNode auth = JSON.readTree(r.body()).path("auth");
            String valor = auth.path("client_token").asText("");
            long dura = auth.path("lease_duration").asLong(0);
            if (valor.isEmpty() || dura <= 0) {
                throw new CredencialOpenBaoException("respuesta de inicio de sesión incompleta");
            }
            return new Token(valor, bases.get(base), antes, antes.plusSeconds(dura));
        } catch (IOException e) {
            throw new CredencialOpenBaoException("no se pudo iniciar sesión en OpenBao", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CredencialOpenBaoException("inicio de sesión en OpenBao interrumpido", e);
        }
    }
}
