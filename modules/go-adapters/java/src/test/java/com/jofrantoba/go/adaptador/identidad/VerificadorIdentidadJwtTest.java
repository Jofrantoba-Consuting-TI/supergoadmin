package com.jofrantoba.go.adaptador.identidad;

import com.jofrantoba.go.adaptador.identidad.VerificadorIdentidadJwt.ClaimsIdentidad;
import com.jofrantoba.go.adaptador.transporte.ModoTransporte;
import com.jofrantoba.go.contracts.dto.IdentidadVerificada;
import com.jofrantoba.go.contracts.puerto.VerificadorIdentidad.IdentidadRechazadaException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Tokens reales contra un servidor de claves local. Paridad con la suite .NET. */
class VerificadorIdentidadJwtTest {

    private static final String EMISOR = "https://idp.lab/realms/go";

    private HttpServer idp;
    private volatile JWKSet publicadas;
    private RSAKey clave;
    private VerificadorIdentidadJwt verificador;

    @BeforeEach
    void iniciar() throws Exception {
        clave = new RSAKeyGenerator(2048).keyID("k1").generate();
        publicadas = new JWKSet(clave.toPublicJWK());
        idp = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        idp.createContext("/certs", x -> {
            byte[] b = publicadas.toString().getBytes(StandardCharsets.UTF_8);
            x.getResponseHeaders().add("Content-Type", "application/json");
            x.sendResponseHeaders(200, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        idp.start();
        verificador = new VerificadorIdentidadJwt(URI.create("http://127.0.0.1:" + idp.getAddress().getPort() + "/certs"),
                EMISOR, "mi-app", ClaimsIdentidad.keycloak(), ModoTransporte.PLANO);
    }

    @AfterEach
    void detener() {
        idp.stop(0);
    }

    private static JWTClaimsSet claims(Consumer<JWTClaimsSet.Builder> cambio) {
        JWTClaimsSet.Builder b = new JWTClaimsSet.Builder().issuer(EMISOR).audience("mi-app").subject("ana")
                .claim("tenant", "empresa-a").claim("realm_access", Map.of("roles", List.of("lectura", "ventas")))
                .issueTime(Date.from(Instant.now())).expirationTime(Date.from(Instant.now().plusSeconds(300)));
        cambio.accept(b);
        return b.build();
    }

    private static String firmar(RSAKey k, Consumer<JWTClaimsSet.Builder> cambio) throws Exception {
        SignedJWT t = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).type(JOSEObjectType.JWT)
                .keyID(k.getKeyID()).build(), claims(cambio));
        t.sign(new RSASSASigner(k));
        return t.serialize();
    }

    private void rechaza(String token) {
        assertThrows(IdentidadRechazadaException.class, () -> verificador.verificar(token));
    }

    @Test
    void acepta_un_token_valido_y_extrae_la_identidad() throws Exception {
        IdentidadVerificada i = verificador.verificar(firmar(clave, b -> { }));
        assertEquals("ana", i.usuario());
        assertEquals("empresa-a", i.empresa());
        assertEquals(Set.of("lectura", "ventas"), i.roles());
    }

    @Test
    void rechaza_lo_que_no_es_para_esta_app_o_no_esta_vigente() throws Exception {
        rechaza(firmar(clave, b -> b.issuer("https://otro.lab")));
        rechaza(firmar(clave, b -> b.audience("otra-app")));
        rechaza(firmar(clave, b -> b.audience((String) null)));
        rechaza(firmar(clave, b -> b.expirationTime(Date.from(Instant.now().minusSeconds(120)))));
        rechaza(firmar(clave, b -> b.expirationTime(null)));
        rechaza(firmar(clave, b -> b.issueTime(null)));
        rechaza(firmar(clave, b -> b.notBeforeTime(Date.from(Instant.now().plusSeconds(300)))));
    }

    @Test
    void rechaza_firmas_que_no_son_del_idp() throws Exception {
        rechaza(firmar(new RSAKeyGenerator(2048).keyID("k1").generate(), b -> { }));
        rechaza(new PlainJWT(claims(b -> { })).serialize());
        // Clásico: firmar con HMAC usando la clave pública como secreto.
        SignedJWT hmac = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).type(JOSEObjectType.JWT)
                .keyID("k1").build(), claims(b -> { }));
        hmac.sign(new MACSigner(clave.toRSAPublicKey().getEncoded()));
        rechaza(hmac.serialize());
        rechaza("no-es-un-token");
    }

    @Test
    void sin_empresa_se_rechaza_y_sin_roles_queda_sin_ninguno() throws Exception {
        rechaza(firmar(clave, b -> b.claim("tenant", null)));
        rechaza(firmar(clave, b -> b.claim("tenant", " ")));
        rechaza(firmar(clave, b -> b.claim("tenant", List.of("empresa-a", "empresa-b"))));
        assertEquals(Set.of(), verificador.verificar(firmar(clave, b -> b.claim("realm_access", null))).roles());
    }

    @Test
    void si_el_idp_cambia_su_clave_se_lee_la_nueva() throws Exception {
        verificador.verificar(firmar(clave, b -> { }));
        RSAKey nueva = new RSAKeyGenerator(2048).keyID("k2").generate();
        publicadas = new JWKSet(nueva.toPublicJWK());
        assertEquals("ana", verificador.verificar(firmar(nueva, b -> { })).usuario());
    }

    @Test
    void en_tls_no_se_admiten_claves_por_http() {
        assertThrows(IllegalArgumentException.class, () -> new VerificadorIdentidadJwt(URI.create("http://idp.lab/certs"),
                EMISOR, "mi-app", ClaimsIdentidad.keycloak(), ModoTransporte.TLS));
    }
}
