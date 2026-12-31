package com.jofrantoba.go.gobierno.control;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jofrantoba.go.adaptador.gobierno.MaterialMtls;
import com.jofrantoba.go.contracts.dto.AmbitoAcceso;
import com.jofrantoba.go.contracts.dto.Autorizacion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.IdentidadVerificada;
import com.jofrantoba.go.contracts.puerto.VerificadorIdentidad;
import com.jofrantoba.go.cp.proceso.AccesoDenegadoException;
import com.jofrantoba.go.gobierno.proceso.Actor;
import com.jofrantoba.go.gobierno.proceso.ProcesoAutorizar;
import com.jofrantoba.go.gobierno.proceso.ProcesoConcesiones;
import com.jofrantoba.go.gobierno.proceso.ProcesoCredenciales;
import com.jofrantoba.go.gobierno.proceso.ProcesoDefiniciones;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLPeerUnverifiedException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Dos puertas separadas, ambas por HTTPS:
 * <ul>
 *   <li><b>Aplicaciones</b>: exige certificado de cliente. La identidad sale de ahí; lo que diga la petición no cuenta.</li>
 *   <li><b>Personas</b>: exige el token del IdP. Sus roles y su empresa salen de ese token.</li>
 * </ul>
 */
public final class ServidorGobierno implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(ServidorGobierno.class.getName());
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_CUERPO = 5_000_000;

    private final ProcesoAutorizar autorizar;
    private final ProcesoConcesiones concesiones;
    private final ProcesoDefiniciones definiciones;
    private final ProcesoCredenciales credenciales; // null = no entrega credenciales
    private final VerificadorIdentidad idp;
    private final HttpsServer aplicaciones;
    private final HttpsServer personas;
    private final ScheduledExecutorService retiro = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("go-retiro").factory());
    private final ExecutorService hilos = Executors.newVirtualThreadPerTaskExecutor();

    private record Respuesta(int estado, String tipo, byte[] cuerpo) {
        static Respuesta json(Object o) throws JsonProcessingException {
            return new Respuesta(200, "application/json", JSON.writeValueAsBytes(o));
        }
    }

    @FunctionalInterface
    private interface Accion {
        Respuesta hacer(HttpExchange x) throws IOException;
    }

    /** @param credenciales {@code null} si cada aplicación pide las suyas a OpenBao */
    public ServidorGobierno(ProcesoAutorizar autorizar, ProcesoConcesiones concesiones, ProcesoDefiniciones definiciones, ProcesoCredenciales credenciales,
                            VerificadorIdentidad idp, MaterialMtls identidad, int puertoAplicaciones, int puertoPersonas) throws IOException {
        this.autorizar = autorizar;
        this.concesiones = concesiones;
        this.definiciones = definiciones;
        this.credenciales = credenciales;
        this.idp = idp;
        this.aplicaciones = servidor(identidad, puertoAplicaciones, true);
        this.personas = servidor(identidad, puertoPersonas, false);
        aplicaciones.createContext("/", x -> atender(x, this::paraAplicaciones));
        personas.createContext("/", x -> atender(x, this::paraPersonas));
    }

    private HttpsServer servidor(MaterialMtls identidad, int puerto, boolean exigirCertificado) throws IOException {
        HttpsServer s = HttpsServer.create(new InetSocketAddress(puerto), 0);
        s.setExecutor(hilos);
        s.setHttpsConfigurator(new HttpsConfigurator(identidad.contexto()) {
            @Override
            public void configure(HttpsParameters p) {
                SSLParameters ssl = getSSLContext().getDefaultSSLParameters();
                ssl.setProtocols(new String[]{"TLSv1.3"});
                ssl.setNeedClientAuth(exigirCertificado);
                p.setSSLParameters(ssl);
            }
        });
        return s;
    }

    public void iniciar() {
        aplicaciones.start();
        personas.start();
        if (credenciales != null) {
            retiro.scheduleWithFixedDelay(() -> {
                try {
                    credenciales.retirarSinConcesion();
                } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.ERROR, "no se pudieron retirar todas las credenciales sin concesión", e);
                }
            }, 1, 1, TimeUnit.SECONDS);
        }
    }

    public int puertoAplicaciones() {
        return aplicaciones.getAddress().getPort();
    }

    public int puertoPersonas() {
        return personas.getAddress().getPort();
    }

    @Override
    public void close() {
        aplicaciones.stop(0);
        personas.stop(0);
        retiro.shutdownNow();
        hilos.shutdownNow();
    }

    // ---------- Aplicaciones ----------

    private Respuesta paraAplicaciones(HttpExchange x) throws IOException {
        String ruta = x.getRequestURI().getPath();
        exigir(x.getRequestMethod().equals("POST") && (ruta.equals("/v1/authorizations")
                || credenciales != null && (ruta.equals("/v1/credentials") || ruta.equals("/v1/credentials/revoke"))));
        String quien = spiffeId((HttpsExchange) x);
        if (ruta.equals("/v1/credentials")) {
            JsonNode n = JSON.readTree(cuerpo(x));
            CredencialEfimera c = credenciales.entregar(quien, n.path("tenant").asText(), n.path("dataSource").asText(), n.path("accessProfile").asText());
            return Respuesta.json(Map.of("credential", c.leaseId(), "username", c.usuario(), "password", new String(c.secreto()), "expiresAt", c.expiraEn().toString()));
        }
        if (ruta.equals("/v1/credentials/revoke")) {
            credenciales.devolver(quien, JSON.readTree(cuerpo(x)).path("credential").asText());
            return Respuesta.json(Map.of("ok", true));
        }
        List<AmbitoAcceso> ambitos = new ArrayList<>();
        for (JsonNode n : JSON.readTree(cuerpo(x)).path("scopes")) {
            String modo = n.path("accessMode").asText("user");
            if (!modo.equals("user") && !modo.equals("machine")) {
                throw new IllegalArgumentException("accessMode debe ser user o machine");
            }
            ambitos.add(new AmbitoAcceso(n.path("tenant").asText(), n.path("databaseService").asText(),
                    n.path("accessProfile").asText(), modo.equals("machine")));
        }
        var raiz = JSON.createObjectNode();
        var l = raiz.putArray("authorizations");
        for (Optional<Autorizacion> r : autorizar.autorizar(quien, ambitos)) {
            var n = l.addObject().put("allowed", r.isPresent());
            r.ifPresent(a -> {
                n.put("grant", a.concesion()).put("workload", a.workload()).put("environment", a.entorno()).put("dataSource", a.fuente())
                        .put("policyVersion", a.versionPolitica()).put("grantExpiresAt", a.concesionExpira().toString())
                        .put("ttlMillis", a.vigencia().toMillis());
                var ops = n.putArray("operations");
                a.operaciones().stream().sorted().forEach(ops::add);
            });
        }
        return Respuesta.json(raiz);
    }

    /** El TLS ya comprobó la cadena. Debe haber un solo URI, y el certificado seguir vigente aunque la conexión sea vieja. */
    private static String spiffeId(HttpsExchange x) {
        try {
            X509Certificate c = (X509Certificate) x.getSSLSession().getPeerCertificates()[0];
            c.checkValidity();
            Collection<List<?>> alternos = c.getSubjectAlternativeNames();
            List<String> uris = alternos == null ? List.of()
                    : alternos.stream().filter(n -> Integer.valueOf(6).equals(n.get(0))).map(n -> (String) n.get(1)).toList();
            if (uris.size() == 1 && uris.getFirst().startsWith("spiffe://")) {
                return uris.getFirst();
            }
        } catch (SSLPeerUnverifiedException | CertificateException e) {
            LOG.log(System.Logger.Level.DEBUG, "certificado de cliente rechazado", e);
        }
        throw new VerificadorIdentidad.IdentidadRechazadaException("el certificado no identifica a un componente", null);
    }

    // ---------- Personas ----------

    private Respuesta paraPersonas(HttpExchange x) throws IOException {
        String cabecera = x.getRequestHeaders().getFirst("Authorization");
        if (cabecera == null || !cabecera.startsWith("Bearer ")) {
            throw new VerificadorIdentidad.IdentidadRechazadaException("falta el token", null);
        }
        IdentidadVerificada i = idp.verificar(cabecera.substring(7));
        Actor actor = new Actor(i.usuario(), i.empresa(), i.roles());
        String ruta = x.getRequestMethod() + " " + x.getRequestURI().getPath();
        try {
            return administrar(x, actor, ruta);
        } catch (AccesoDenegadoException e) {
            autorizar.auditarRechazo(actor.usuario(), ruta, e.getMessage());
            throw e;
        }
    }

    private Respuesta administrar(HttpExchange x, Actor actor, String ruta) throws IOException {
        String consulta = x.getRequestURI().getQuery();
        switch (ruta) {
            case "GET /v1/export":
                return new Respuesta(200, "application/yaml", definiciones.exportar(actor).getBytes(StandardCharsets.UTF_8));
            case "POST /v1/import":
                boolean simular = "dryRun=true".equals(consulta);
                exigir(consulta == null || simular || consulta.equals("dryRun=false"));
                return Respuesta.json(Map.of("dryRun", simular, "changes",
                        definiciones.importar(actor, new String(cuerpo(x), StandardCharsets.UTF_8), simular).stream()
                                .map(c -> Map.of("document", c.documento(), "kind", c.kind(), "name", c.nombre(), "effect", c.efecto())).toList()));
            case "GET /v1/grants":
                return Respuesta.json(concesiones.listar(actor, consulta != null && consulta.startsWith("state=") ? consulta.substring(6) : null));
            case "POST /v1/grants":
                return Respuesta.json(Map.of("name", concesiones.solicitar(actor, new String(cuerpo(x), StandardCharsets.UTF_8))));
            default:
        }
        String[] p = ruta.split("/"); // "POST ", v1, grants, nombre, decisión · "POST ", v1, policies, servicio, perfil, versión, approve
        exigir(p[0].equals("POST ") && p.length > 4);
        String motivo = JSON.readTree(cuerpo(x)).path("reason").asText("");
        if (p.length == 5 && p[2].equals("grants")) {
            concesiones.decidir(actor, p[3], decision(p[4]), motivo);
        } else {
            exigir(p.length == 7 && p[2].equals("policies") && p[6].equals("approve") && p[5].matches("\\d{1,9}"));
            concesiones.aprobarPolitica(actor, p[3], p[4], Integer.parseInt(p[5]), motivo);
        }
        return Respuesta.json(Map.of("ok", true));
    }

    private static ProcesoConcesiones.Decision decision(String s) {
        for (ProcesoConcesiones.Decision d : ProcesoConcesiones.Decision.values()) {
            if (d.name().toLowerCase(Locale.ROOT).equals(s)) {
                return d;
            }
        }
        throw new RutaDesconocida();
    }

    // ---------- Común ----------

    private static final class RutaDesconocida extends RuntimeException {
    }

    private static void exigir(boolean ruta) {
        if (!ruta) {
            throw new RutaDesconocida();
        }
    }

    private static byte[] cuerpo(HttpExchange x) throws IOException {
        byte[] b = x.getRequestBody().readNBytes(MAX_CUERPO + 1);
        if (b.length > MAX_CUERPO) {
            throw new IllegalArgumentException("petición demasiado grande");
        }
        return b;
    }

    private static void atender(HttpExchange x, Accion accion) throws IOException {
        Respuesta r;
        try {
            r = accion.hacer(x);
        } catch (RutaDesconocida e) {
            r = error(404, "no existe");
        } catch (VerificadorIdentidad.IdentidadRechazadaException e) {
            r = error(401, e.getMessage());
        } catch (AccesoDenegadoException e) {
            r = error(403, e.getMessage());
        } catch (ProcesoCredenciales.SinLugarException e) {
            r = error(429, e.getMessage());
        } catch (JsonProcessingException e) {
            r = error(400, "JSON no válido");
        } catch (IllegalArgumentException e) {
            r = error(400, e.getMessage());
        } catch (RuntimeException e) { // el detalle queda aquí, no en la respuesta
            LOG.log(System.Logger.Level.ERROR, "fallo al atender " + x.getRequestURI().getPath(), e);
            r = error(503, "el servicio no pudo responder");
        }
        try (x) {
            x.getResponseHeaders().set("Content-Type", r.tipo());
            x.getResponseHeaders().set("Cache-Control", "no-store");
            x.sendResponseHeaders(r.estado(), r.cuerpo().length);
            x.getResponseBody().write(r.cuerpo());
        }
    }

    private static Respuesta error(int estado, String mensaje) throws JsonProcessingException {
        return new Respuesta(estado, "application/json", JSON.writeValueAsBytes(Map.of("error", String.valueOf(mensaje))));
    }
}
