package com.jofrantoba.go.adaptador.gobierno;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jofrantoba.go.contracts.dto.AmbitoAcceso;
import com.jofrantoba.go.contracts.dto.Autorizacion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.ClienteGobierno;
import com.jofrantoba.go.contracts.puerto.ProveedorCredencial;
import com.jofrantoba.go.contracts.puerto.RevocadorCredencial;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** {@link ClienteGobierno} por HTTPS con certificado de cliente: ese certificado es la identidad de la aplicación. */
public final class ClienteGobiernoHttp implements ClienteGobierno {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpClient http;
    private final URI base;
    private final Duration espera;

    /** @param base dirección del servicio, por ejemplo {@code https://go-gobierno:8443} */
    public ClienteGobiernoHttp(URI base, MaterialMtls identidad) {
        this(base, identidad, Duration.ofSeconds(3));
    }

    public ClienteGobiernoHttp(URI base, MaterialMtls identidad, Duration espera) {
        if (!"https".equalsIgnoreCase(base.getScheme())) {
            throw new IllegalArgumentException("el plano de control se consulta por https");
        }
        this.base = base;
        this.espera = espera;
        this.http = HttpClient.newBuilder().sslContext(identidad.contexto()).connectTimeout(espera)
                .version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @Override
    public List<Optional<Autorizacion>> autorizar(List<AmbitoAcceso> ambitos) {
        var raiz = JSON.createObjectNode();
        var scopes = raiz.putArray("scopes");
        for (AmbitoAcceso a : ambitos) {
            scopes.addObject().put("tenant", a.empresa()).put("databaseService", a.servicio())
                    .put("accessProfile", a.perfil()).put("accessMode", a.maquina() ? "machine" : "user");
        }
        try {
            HttpResponse<byte[]> r = http.send(HttpRequest.newBuilder(base.resolve("/v1/authorizations")).timeout(espera)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(raiz))).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            if (r.statusCode() != 200) {
                throw new IllegalStateException("el plano de control respondió " + r.statusCode());
            }
            JsonNode l = JSON.readTree(r.body()).path("authorizations");
            if (l.size() != ambitos.size()) {
                throw new IllegalStateException("respuesta incompleta del plano de control");
            }
            List<Optional<Autorizacion>> salida = new ArrayList<>();
            for (JsonNode n : l) {
                salida.add(n.path("allowed").asBoolean(false) ? Optional.of(leer(n)) : Optional.empty());
            }
            return salida;
        } catch (IOException e) {
            throw new IllegalStateException("no se pudo consultar al plano de control", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("consulta al plano de control interrumpida", e);
        }
    }

    /**
     * Credenciales de BD entregadas por el plano de control, y solo con una concesión vigente. La aplicación no necesita
     * ningún permiso en OpenBao. Cada credencial cuenta contra el límite de la base hasta que se revoca: hay que pasar el
     * mismo objeto a {@code OpcionesRotacion} para que se devuelva al cerrar la conexión.
     */
    public CredencialesGobierno credenciales() {
        return new CredencialesGobierno();
    }

    public final class CredencialesGobierno implements ProveedorCredencial, RevocadorCredencial {

        private CredencialesGobierno() {
        }

        @Override
        public CredencialEfimera obtener(Descriptor d) {
            JsonNode n = enviar("/v1/credentials", JSON.createObjectNode().put("tenant", d.empresa()).put("dataSource", d.fuente())
                    .put("accessProfile", d.rol()));
            return new CredencialEfimera(n.required("username").asText(), n.required("password").asText().toCharArray(),
                    n.required("credential").asText(), Instant.parse(n.required("expiresAt").asText()));
        }

        @Override
        public void revocar(String id) {
            if (id != null && !id.isBlank()) {
                enviar("/v1/credentials/revoke", JSON.createObjectNode().put("credential", id));
            }
        }

        private JsonNode enviar(String ruta, JsonNode cuerpo) {
            try {
                HttpResponse<byte[]> r = http.send(HttpRequest.newBuilder(base.resolve(ruta)).timeout(espera.multipliedBy(3)) // pasa por OpenBao y la BD
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(cuerpo))).build(), HttpResponse.BodyHandlers.ofByteArray());
                return switch (r.statusCode()) {
                    case 200 -> JSON.readTree(r.body());
                    case 403 -> throw new CredencialNegadaException("el plano de control no concede esa credencial");
                    case 429 -> throw new CredencialNegadaException("la base llegó a su límite de conexiones");
                    default -> throw new IllegalStateException("el plano de control respondió " + r.statusCode());
                };
            } catch (IOException e) {
                throw new IllegalStateException("no se pudo consultar al plano de control", e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("consulta al plano de control interrumpida", e);
            }
        }
    }

    /** El plano de control respondió que no: sin concesión vigente, o sin lugar en la base. */
    public static final class CredencialNegadaException extends IllegalStateException {
        public CredencialNegadaException(String mensaje) {
            super(mensaje);
        }
    }

    private static Autorizacion leer(JsonNode n) {
        Set<String> operaciones = new HashSet<>();
        n.required("operations").forEach(o -> operaciones.add(o.asText()));
        return new Autorizacion(n.required("grant").asText(), n.required("workload").asText(), n.required("environment").asText(),
                n.required("dataSource").asText(), operaciones, n.required("policyVersion").asInt(),
                Instant.parse(n.required("grantExpiresAt").asText()), Duration.ofMillis(n.required("ttlMillis").asLong()));
    }
}
