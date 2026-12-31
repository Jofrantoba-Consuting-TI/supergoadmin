package com.jofrantoba.go.gobierno;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jofrantoba.go.adaptador.gobierno.MaterialMtls;
import com.jofrantoba.go.adaptador.openbao.ProveedorCredencialOpenBao;
import com.jofrantoba.go.adaptador.openbao.ProveedorCredencialOpenBao.CredencialOpenBaoException;
import com.jofrantoba.go.adaptador.openbao.RevocadorCredencialOpenBao;
import com.jofrantoba.go.adaptador.openbao.SesionOpenBao;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.MountableFile;

import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OpenBao como en producción, con los archivos que se entregan en {@code openbao/produccion}: tres nodos con disco y TLS, raíz
 * en un equipo sin red, claves repartidas (3 de 5), sin token raíz y administrado por personas con su token del IdP.
 */
class OpenBaoProduccionE2ETest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path OPENBAO = Path.of("../openbao").toAbsolutePath().normalize();
    private static final String PAGOS = "spiffe://prod.supergoadmin.io/tiendapay/pagos-api";
    private static final Descriptor D = new Descriptor("d", "norte", "x", "POSTGRESQL", "127.0.0.1", 1, "x", "SET_ROLE", "database/creds/norte-operaciones-rw");

    private final List<GenericContainer<?>> nodos = new ArrayList<>();
    private final List<Integer> puertos = new ArrayList<>();
    private Lab lab;

    private static String en(GenericContainer<?> c, String orden) throws Exception {
        Container.ExecResult r = c.execInContainer("sh", "-c", orden);
        assertEquals(0, r.getExitCode(), orden + "\n" + r.getStdout() + r.getStderr());
        return r.getStdout();
    }

    private String bao(int nodo, String token, String orden) throws Exception {
        return en(nodos.get(nodo), entorno(token) + orden);
    }

    private int falla(String token, String orden) throws Exception {
        return nodos.getFirst().execInContainer("sh", "-c", entorno(token) + orden).getExitCode();
    }

    private static String entorno(String token) {
        return "export BAO_ADDR=https://localhost:8200 BAO_CACERT=/tls/ca.pem BAO_TOKEN='" + token + "'; ";
    }

    private JsonNode salud(int nodo) throws Exception {
        return JSON.readTree(nodos.get(nodo).execInContainer("sh", "-c", entorno("") + "bao status -format=json").getStdout()); // sellado: sale con 2
    }

    private void abrir(int nodo, List<String> claves) throws Exception {
        for (String k : claves.subList(0, 3)) {
            bao(nodo, "", "bao operator unseal " + k + " >/dev/null");
        }
    }

    private int lider() throws Exception {
        for (int i = 0; i < 3; i++) {
            if (nodos.get(i).isRunning() && en(nodos.get(i), entorno("") + "bao status -format=json || true").replace(" ", "").contains("\"is_self\":true")) {
                return i;
            }
        }
        return -1;
    }

    private static <T> T hasta(Callable<T> que) throws Exception {
        long fin = System.nanoTime() + 60_000_000_000L;
        while (true) {
            try {
                return que.call();
            } catch (Exception | AssertionError e) {
                if (System.nanoTime() > fin) {
                    throw e;
                }
                Thread.sleep(200);
            }
        }
    }

    private boolean existe(String usuario) throws Exception {
        try (Connection c = lab.admin("postgres")) {
            return "1".equals(Lab.uno(c, "select count(*) from pg_roles where rolname = '" + usuario + "'"));
        }
    }

    private static String persona(KeyPair idp, String quien, String rol) throws Exception {
        long ahora = System.currentTimeMillis();
        var t = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), new JWTClaimsSet.Builder().issuer("https://idp").audience("openbao").subject(quien)
                .claim("realm_access", Map.of("roles", List.of(rol))).issueTime(new Date(ahora)).expirationTime(new Date(ahora + 600_000)).build());
        t.sign(new RSASSASigner(idp.getPrivate()));
        return t.serialize();
    }

    private String entrar(String jwt, String rol) throws Exception {
        return bao(0, "", "bao write -field=token auth/jwt/login role=" + rol + " jwt=" + jwt).strip();
    }

    @Test
    void sigue_atendiendo_sin_lider_conserva_todo_al_reiniciar_y_nadie_tiene_la_llave_maestra() throws Exception {
        lab = new Lab();
        Path dir = Files.createTempDirectory("go-openbao-");
        try (Network red = Network.newNetwork();
             GenericContainer<?> raiz = new GenericContainer<>("valkey/valkey:8.1-alpine").withNetworkMode("none").withCommand("sleep", "600")
                     .withEnv("GO_RAIZ_CLAVE_ARCHIVO", "/frase").withCopyToContainer(Transferable.of("frase-del-laboratorio"), "/frase")
                     .withCopyFileToContainer(MountableFile.forHostPath(OPENBAO.resolve("produccion/raiz.sh")), "/raiz.sh")
                     .waitingFor(Wait.forSuccessfulCommand("true"))) {
            raiz.start();
            en(raiz, "sh /raiz.sh crear /ca");
            assertTrue(en(raiz, "cat /ca/raiz.key").contains("ENCRYPTED"));

            // ---- Tres nodos con disco y TLS
            for (int i = 1; i <= 3; i++) {
                String n = "openbao-" + i;
                en(raiz, "sh /raiz.sh nodo /ca /" + n + " " + n + " localhost && chmod 644 /" + n + "/*");
                try (ServerSocket s = new ServerSocket(0)) {
                    puertos.add(s.getLocalPort());
                }
                var c = new GenericContainer<>("openbao/openbao:2.2.0").withNetwork(red).withNetworkAliases(n).withExposedPorts(8200)
                        .withEnv(Map.of("BAO_RAFT_NODE_ID", n, "BAO_API_ADDR", "https://" + n + ":8200", "BAO_CLUSTER_ADDR", "https://" + n + ":8201"))
                        .withExtraHost("host.docker.internal", "host-gateway").withCommand("server")
                        .withCopyFileToContainer(MountableFile.forHostPath(OPENBAO.resolve("produccion/nodo.hcl")), "/openbao/config/nodo.hcl")
                        .withCopyFileToContainer(MountableFile.forHostPath(OPENBAO.resolve("produccion/iniciar.sh")), "/iniciar.sh")
                        .withCopyFileToContainer(MountableFile.forHostPath(OPENBAO.resolve("pki.sh")), "/pki.sh")
                        .waitingFor(Wait.forLogMessage(".*server started.*", 1));
                c.setPortBindings(List.of(puertos.get(i - 1) + ":8200")); // el mismo puerto al reiniciar
                for (String f : List.of("nodo.pem", "nodo.key", "ca.pem")) {
                    c.withCopyToContainer(Transferable.of(en(raiz, "cat /" + n + "/" + f)), "/tls/" + f);
                }
                nodos.add(c);
            }
            nodos.parallelStream().forEach(GenericContainer::start);
            Files.writeString(dir.resolve("ca.pem"), en(raiz, "cat /ca/raiz.pem"));

            JsonNode ini = JSON.readTree(bao(0, "", "bao operator init -key-shares=5 -key-threshold=3 -format=json"));
            List<String> claves = JSON.convertValue(ini.path("unseal_keys_b64"), JSON.getTypeFactory().constructCollectionType(List.class, String.class));
            String maestro = ini.path("root_token").asText();
            abrir(0, claves);
            for (int i : new int[]{1, 2}) {
                int n = i;
                hasta(() -> {
                    assertTrue(salud(n).path("initialized").asBoolean());
                    return null;
                });
                abrir(n, claves);
            }
            hasta(() -> {
                assertEquals(3, JSON.readTree(bao(0, maestro, "bao operator raft list-peers -format=json")).path("data").path("config").path("servers").size());
                return null;
            });

            // ---- Se configura, se anula el token raíz y quedan las personas
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            KeyPair idp = g.generateKeyPair();
            nodos.getFirst().copyFileToContainer(Transferable.of("-----BEGIN PUBLIC KEY-----\n"
                    + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(idp.getPublic().getEncoded()) + "\n-----END PUBLIC KEY-----\n"), "/tmp/idp.pem");
            hasta(() -> bao(0, maestro, "sh /iniciar.sh configurar prod https://idp @/tmp/idp.pem"));
            bao(0, maestro, "sh /iniciar.sh configurar prod https://idp @/tmp/idp.pem"); // repetible
            String nodosAntes = bao(0, maestro, "bao operator raft list-peers");
            int cierre = falla(maestro, "sh /iniciar.sh cerrar");
            System.out.println("[GO-OPENBAO] primer intento de cerrar: salida " + cierre + "\n" + nodosAntes);
            if (cierre != 0) {
                assertEquals(3, cierre, "solo puede negarse porque aún no votan los tres");
                long t0 = System.nanoTime();
                hasta(() -> bao(0, maestro, "sh /iniciar.sh cerrar"));
                System.out.printf("[GO-OPENBAO] los tres votan %d ms después%n", (System.nanoTime() - t0) / 1_000_000);
            }
            assertNotEquals(0, falla(maestro, "bao secrets list"), "el token raíz ya no sirve");

            assertNotEquals(0, falla("", "bao write auth/jwt/login role=openbao-admin-bd jwt=" + persona(idp, "eva", "openbao-admin-pki")), "rol ajeno");
            String bd = entrar(persona(idp, "ivan", "openbao-admin-bd"), "openbao-admin-bd");
            String pki = entrar(persona(idp, "eva", "openbao-admin-pki"), "openbao-admin-pki");

            try (Connection c = lab.admin("postgres"); var s = c.createStatement()) {
                s.execute("CREATE ROLE openbao SUPERUSER LOGIN PASSWORD 'provisional'");
            }
            bao(0, bd, "bao write database/config/pg plugin_name=postgresql-database-plugin allowed_roles='*' username=openbao password=provisional"
                    + " connection_url='postgresql://{{username}}:{{password}}@host.docker.internal:" + lab.pg.getMappedPort(5432) + "/postgres?sslmode=disable' >/dev/null"
                    + " && bao write -force database/rotate-root/pg >/dev/null");
            assertThrows(java.sql.SQLException.class, () -> DriverManager.getConnection(lab.url("postgres"), "openbao", "provisional"), "esa clave ya solo la sabe OpenBao");
            bao(0, bd, "bao write database/roles/norte-operaciones-rw db_name=pg default_ttl=10m max_ttl=10m creation_statements="
                    + "\"CREATE ROLE \\\"{{name}}\\\" LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}' CONNECTION LIMIT 1\"");

            // ---- Intermedia firmada por la raíz sin red
            String csr = bao(0, pki, "sh /pki.sh csr prod");
            raiz.copyFileToContainer(Transferable.of(csr), "/tmp/prod.csr");
            en(raiz, "sh /raiz.sh intermedia /ca /tmp/prod.csr /tmp/prod.pem");
            nodos.getFirst().copyFileToContainer(Transferable.of(en(raiz, "cat /tmp/prod.pem")), "/tmp/prod.pem");
            bao(0, pki, "sh /pki.sh instalar prod /tmp/prod.pem && sh /pki.sh gobierno prod go-gobierno norte-operaciones-rw"
                    + " && sh /pki.sh componente prod tiendapay pagos-api norte-operaciones-rw");

            // Cada administrador, solo lo suyo.
            assertNotEquals(0, falla(bd, "bao read database/creds/norte-operaciones-rw"));
            assertNotEquals(0, falla(bd, "sh /pki.sh componente prod tiendapay intruso norte-operaciones-rw"));
            assertNotEquals(0, falla(pki, "bao read database/creds/norte-operaciones-rw"));
            assertNotEquals(0, falla(pki, "bao write database/roles/x db_name=pg"));
            assertNotEquals(0, falla(pki, "bao audit disable file"));

            // ---- La aplicación
            JsonNode x = JSON.readTree(bao(0, pki, "bao write -format=json pki_prod/issue/prod.tiendapay.pagos-api common_name=prod.tiendapay.pagos-api"
                    + " exclude_cn_from_sans=true private_key_format=pkcs8 uri_sans=" + PAGOS)).path("data");
            Files.writeString(dir.resolve("app.key"), x.path("private_key").asText() + "\n");
            Files.writeString(dir.resolve("app.crt"), x.path("certificate").asText() + "\n" + x.path("issuing_ca").asText() + "\n");
            int primero = lider();
            List<URI> direcciones = new ArrayList<>(); // el líder va primero: es el que se cae
            for (int i = 0; i < 3; i++) {
                direcciones.add(URI.create("https://localhost:" + puertos.get((primero + i) % 3)));
            }
            var sesion = new SesionOpenBao(direcciones, new MaterialMtls(dir.resolve("app.crt"), dir.resolve("app.key"), dir.resolve("ca.pem")),
                    "prod.tiendapay.pagos-api", Duration.ofSeconds(3));
            var credenciales = new ProveedorCredencialOpenBao(sesion);
            CredencialEfimera antes = credenciales.obtener(D);
            assertTrue(existe(antes.usuario()));

            // ---- Se cae el líder
            nodos.get(primero).getDockerClient().killContainerCmd(nodos.get(primero).getContainerId()).exec();
            long t = System.nanoTime();
            hasta(() -> credenciales.obtener(D));
            System.out.printf("[GO-OPENBAO] líder caído: vuelve a entregar credenciales en %d ms%n", (System.nanoTime() - t) / 1_000_000);
            assertNotEquals(primero, lider());

            // Vuelve, pero sellado: quien lo tenga primero en la lista pasa al siguiente.
            nodos.get(primero).getDockerClient().startContainerCmd(nodos.get(primero).getContainerId()).exec();
            hasta(() -> {
                assertTrue(salud(primero).path("sealed").asBoolean());
                return null;
            });
            var nueva = new ProveedorCredencialOpenBao(new SesionOpenBao(direcciones, new MaterialMtls(dir.resolve("app.crt"), dir.resolve("app.key"),
                    dir.resolve("ca.pem")), "prod.tiendapay.pagos-api", Duration.ofSeconds(3)));
            assertFalse(nueva.obtener(D).usuario().isBlank(), "el primero de la lista está sellado");
            abrir(primero, claves);

            // ---- Se apaga todo: al volver no atiende hasta reunir tres claves, y conserva permisos y credenciales
            for (var c : nodos) {
                c.getDockerClient().stopContainerCmd(c.getContainerId()).withTimeout(5).exec();
            }
            for (var c : nodos) {
                c.getDockerClient().startContainerCmd(c.getContainerId()).exec();
            }
            hasta(() -> {
                for (int i = 0; i < 3; i++) {
                    assertTrue(salud(i).path("sealed").asBoolean());
                }
                return null;
            });
            assertThrows(CredencialOpenBaoException.class, () -> credenciales.obtener(D));
            bao(0, "", "bao operator unseal " + claves.get(0) + " >/dev/null && bao operator unseal " + claves.get(1) + " >/dev/null");
            assertTrue(salud(0).path("sealed").asBoolean(), "con dos claves no abre");
            bao(0, "", "bao operator unseal " + claves.get(2) + " >/dev/null");
            abrir(1, claves);
            abrir(2, claves);
            CredencialEfimera despues = hasta(() -> credenciales.obtener(D));
            assertTrue(existe(despues.usuario()));
            new RevocadorCredencialOpenBao(sesion).revocar(antes.leaseId());
            assertFalse(existe(antes.usuario()), "recuerda lo que entregó antes de apagarse");

            // ---- Emergencia: un token raíz nuevo exige tres claves
            JsonNode pedido = JSON.readTree(bao(0, "", "bao operator generate-root -init -format=json"));
            String clave = "bao operator generate-root -format=json -nonce=" + pedido.path("nonce").asText() + " ";
            assertFalse(JSON.readTree(bao(0, "", clave + claves.get(0))).path("complete").asBoolean());
            assertFalse(JSON.readTree(bao(0, "", clave + claves.get(3))).path("complete").asBoolean());
            JsonNode listo = JSON.readTree(bao(0, "", clave + claves.get(4)));
            assertTrue(listo.path("complete").asBoolean());
            String emergencia = bao(0, "", "bao operator generate-root -decode=" + listo.path("encoded_token").asText() + " -otp=" + pedido.path("otp").asText()).strip();

            // ---- Copia y restauración
            int l = hasta(() -> {
                int i = lider();
                assertTrue(i >= 0);
                return i;
            });
            bao(l, emergencia, "bao operator raft snapshot save /tmp/copia.snap");
            String otroPki = entrar(persona(idp, "eva", "openbao-admin-pki"), "openbao-admin-pki");
            bao(0, otroPki, "sh /pki.sh baja prod tiendapay pagos-api");
            assertThrows(CredencialOpenBaoException.class, () -> credenciales.obtener(D));
            bao(l, emergencia, "bao operator raft snapshot restore /tmp/copia.snap");
            hasta(() -> credenciales.obtener(D));

            // ---- Auditoría: consta quién entró y no hay secretos
            StringBuilder registro = new StringBuilder();
            for (var c : nodos) {
                registro.append(en(c, "cat /openbao/logs/auditoria.log 2>/dev/null || true"));
            }
            assertTrue(registro.indexOf("\"display_name\":\"jwt-ivan\"") > 0, "quién");
            assertTrue(registro.indexOf("prod.tiendapay.pagos-api") > 0);
            for (String secreto : List.of(new String(despues.secreto()), new String(antes.secreto()), bd, maestro)) {
                assertEquals(-1, registro.indexOf(secreto), "secreto en la auditoría");
            }
            System.out.println("[GO-OPENBAO] auditoría: " + registro.toString().lines().count() + " registros, sin secretos");
        } finally {
            nodos.forEach(GenericContainer::stop);
            lab.close();
            try (var l = Files.walk(dir)) {
                l.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }
}
