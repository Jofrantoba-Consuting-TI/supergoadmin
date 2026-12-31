package com.jofrantoba.go.adaptador.identidad;

import com.jofrantoba.go.adaptador.transporte.ModoTransporte;
import com.jofrantoba.go.contracts.dto.IdentidadVerificada;
import com.jofrantoba.go.contracts.puerto.VerificadorIdentidad;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.DefaultJOSEObjectTypeVerifier;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;

import java.net.MalformedURLException;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * {@link VerificadorIdentidad} para tokens JWT de un IdP OpenID Connect (Keycloak y similares). Comprueba
 * firma, emisor, audiencia y vencimiento; las claves públicas se leen del IdP y se renuevan solas.
 *
 * <p>Solo admite firmas asimétricas. La <b>audiencia</b> debe ser la de esta aplicación: sin ella, un
 * token emitido para otra serviría aquí.
 */
public final class VerificadorIdentidadJwt implements VerificadorIdentidad {

    private static final Set<JWSAlgorithm> FIRMAS = Set.of(JWSAlgorithm.RS256, JWSAlgorithm.PS256, JWSAlgorithm.ES256);

    private final DefaultJWTProcessor<SecurityContext> jwt = new DefaultJWTProcessor<>();
    private final ClaimsIdentidad claims;

    /**
     * De qué claims sale cada dato. Un punto entra en un objeto: {@code realm_access.roles}.
     */
    public record ClaimsIdentidad(String usuario, String empresa, String roles) {

        /** Keycloak; {@code tenant} se agrega con un <i>mapper</i> que el usuario no pueda editar. */
        public static ClaimsIdentidad keycloak() {
            return new ClaimsIdentidad("sub", "tenant", "realm_access.roles");
        }
    }

    /**
     * @param claves dirección de las claves públicas del IdP (JWKS)
     * @param modo   {@link ModoTransporte#TLS} exige https; PLANO es solo para laboratorio
     */
    public VerificadorIdentidadJwt(URI claves, String emisor, String audiencia, ClaimsIdentidad claims,
                                   ModoTransporte modo) {
        if (modo.esTls() && !"https".equalsIgnoreCase(claves.getScheme())) {
            throw new IllegalArgumentException("las claves del IdP deben leerse por https");
        }
        this.claims = claims;
        try {
            jwt.setJWSKeySelector(new JWSVerificationKeySelector<>(FIRMAS,
                    JWKSourceBuilder.create(claves.toURL()).retrying(true).build()));
        } catch (MalformedURLException e) {
            throw new IllegalArgumentException("dirección de claves del IdP no válida", e);
        }
        jwt.setJWSTypeVerifier(new DefaultJOSEObjectTypeVerifier<>(JOSEObjectType.JWT, new JOSEObjectType("at+jwt")));
        jwt.setJWTClaimsSetVerifier(new DefaultJWTClaimsVerifier<>(audiencia,
                new JWTClaimsSet.Builder().issuer(emisor).build(), Set.of("exp", "iat")));
    }

    @Override
    public IdentidadVerificada verificar(String tokenIdp) {
        try {
            JWTClaimsSet c = jwt.process(tokenIdp, null);
            return new IdentidadVerificada(texto(c, claims.usuario()), texto(c, claims.empresa()),
                    roles(valor(c, claims.roles())), c.getIssueTime().toInstant(), c.getExpirationTime().toInstant());
        } catch (Exception e) {
            throw new IdentidadRechazadaException("token de identidad rechazado", e);
        }
    }

    private static Object valor(JWTClaimsSet c, String ruta) {
        Object v = c.toJSONObject();
        for (String paso : ruta.split("\\.")) {
            v = v instanceof Map<?, ?> m ? m.get(paso) : null;
        }
        return v;
    }

    private static String texto(JWTClaimsSet c, String ruta) {
        if (valor(c, ruta) instanceof String s && !s.isBlank()) {
            return s;
        }
        throw new IllegalArgumentException("falta el claim " + ruta);
    }

    private static Set<String> roles(Object v) {
        return v instanceof List<?> l
                ? l.stream().filter(String.class::isInstance).map(String.class::cast).collect(Collectors.toSet()) : Set.of();
    }
}
