package com.jofrantoba.go.adaptador.openbao;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.ProveedorCredencial;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Adaptador Control-Out de {@link ProveedorCredencial} sobre <b>OpenBao</b> (ADR-016),
 * motor de secretos <b>database</b>: cada llamada emite una credencial <b>dinámica y
 * efímera</b> (usuario/clave de BD con lease y TTL), validada por SPK-02. Reemplazo
 * directo del proveedor doble, sin tocar Process.
 *
 * <p>La ruta se deriva de {@link Descriptor#secretoRef()} (p.ej.
 * {@code openbao:database/creds/rol-empresa-a}); el secreto nunca se persiste aquí.
 */
public final class ProveedorCredencialOpenBao implements ProveedorCredencial {

    private final HttpClient http;
    private final String baseUrl;
    private final String token;          // fijo; null si se entra con certificado
    private final SesionOpenBao sesion;  // null si el token es fijo
    private final Duration requestTimeout; // null = sin límite
    private final ObjectMapper om = new ObjectMapper();

    public ProveedorCredencialOpenBao(String baseUrl, String token) {
        this(baseUrl, token, HttpClient.newHttpClient(), null);
    }

    public ProveedorCredencialOpenBao(String baseUrl, String token, HttpClient http) {
        this(baseUrl, token, http, null);
    }

    /**
     * @param requestTimeout tope por petición a OpenBao; si vence, se lanza
     *        {@link CredencialOpenBaoException} (fail-closed). {@code null} = sin tope.
     *        <b>Recomendado en producción</b>: un Vault colgado no debe bloquear la emisión.
     */
    public ProveedorCredencialOpenBao(String baseUrl, String token, HttpClient http, Duration requestTimeout) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.token = token;
        this.sesion = null;
        this.http = http;
        this.requestTimeout = requestTimeout;
    }

    /** Con el certificado de la aplicación, sin token fijo. */
    public ProveedorCredencialOpenBao(SesionOpenBao sesion) {
        this.baseUrl = null;
        this.token = null;
        this.sesion = sesion;
        this.http = sesion.http();
        this.requestTimeout = sesion.espera();
    }

    @Override
    public CredencialEfimera obtener(Descriptor descriptor) {
        String ruta = rutaDesde(descriptor.secretoRef());
        CredencialEfimera c = sesion == null ? pedir(ruta, SesionOpenBao.Token.fijo(token, baseUrl)) : sesion.con(t -> pedir(ruta, t));
        if (c == null) {
            throw new CredencialOpenBaoException("OpenBao respondió 403 en " + ruta);
        }
        return c;
    }

    /** @return {@code null} si OpenBao no lo permite (403) */
    private CredencialEfimera pedir(String ruta, SesionOpenBao.Token t) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(t.base() + "/v1/" + ruta))
                .header("X-Vault-Token", t.valor())
                .GET();
        if (requestTimeout != null) {
            b.timeout(requestTimeout); // un OpenBao colgado no bloquea la emisión → fail-closed
        }
        HttpRequest req = b.build();
        try {
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 403) {
                return null;
            }
            if (resp.statusCode() >= 500) {
                throw new IOException("OpenBao respondió " + resp.statusCode()); // sellado o sin líder: quizá otro nodo pueda
            }
            if (resp.statusCode() != 200) {
                throw new CredencialOpenBaoException(
                        "OpenBao respondió " + resp.statusCode() + " en " + ruta);
            }
            JsonNode root = om.readTree(resp.body());
            JsonNode data = root.path("data");
            String usuario = data.path("username").asText(null);
            String secreto = data.path("password").asText(null);
            if (usuario == null || secreto == null) {
                throw new CredencialOpenBaoException("respuesta sin username/password");
            }
            String leaseId = root.path("lease_id").asText("");
            long ttl = root.path("lease_duration").asLong(0);
            Instant expira = Instant.now().plusSeconds(ttl);
            return new CredencialEfimera(usuario, secreto.toCharArray(), leaseId, expira.isBefore(t.expira()) ? expira : t.expira());
        } catch (IOException e) {
            throw new CredencialOpenBaoException("fallo al obtener credencial dinámica", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CredencialOpenBaoException("interrumpido al obtener credencial dinámica", e);
        }
    }

    @Override
    public List<String> problemasProduccion() {
        return sesion != null ? List.of()
                : List.of("OpenBao con token fijo: cualquier aplicación que lo tenga obtiene las mismas credenciales");
    }

    /** {@code openbao:database/creds/rol} | {@code vault:...} | {@code database/creds/rol} → ruta API. */
    static String rutaDesde(String secretoRef) {
        if (secretoRef == null || secretoRef.isBlank()) {
            throw new CredencialOpenBaoException("secretoRef vacío en el descriptor");
        }
        String s = secretoRef.strip();
        if (s.startsWith("openbao:")) {
            s = s.substring("openbao:".length());
        } else if (s.startsWith("vault:")) {
            s = s.substring("vault:".length());
        }
        return s.startsWith("/") ? s.substring(1) : s;
    }

    /** Falla al emitir la credencial dinámica (fail-closed). */
    public static final class CredencialOpenBaoException extends RuntimeException {
        public CredencialOpenBaoException(String msg) {
            super(msg);
        }

        public CredencialOpenBaoException(String msg, Throwable causa) {
            super(msg, causa);
        }
    }
}
