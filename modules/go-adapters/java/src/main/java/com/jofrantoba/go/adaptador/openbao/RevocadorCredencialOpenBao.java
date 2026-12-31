package com.jofrantoba.go.adaptador.openbao;

import com.jofrantoba.go.contracts.puerto.RevocadorCredencial;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * {@link RevocadorCredencial} sobre OpenBao: {@code sys/leases/revoke} <b>síncrono</b> (al volver,
 * el usuario ya no existe en la BD). El token necesita {@code update} sobre esa ruta.
 */
public final class RevocadorCredencialOpenBao implements RevocadorCredencial {

    private final HttpClient http;
    private final String baseUrl;
    private final String token;          // fijo; null si se entra con certificado
    private final SesionOpenBao sesion;  // null si el token es fijo
    private final Duration requestTimeout;
    private final ObjectMapper om = new ObjectMapper();

    public RevocadorCredencialOpenBao(String baseUrl, String token, HttpClient http, Duration requestTimeout) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.token = token;
        this.sesion = null;
        this.http = http;
        this.requestTimeout = requestTimeout;
    }

    /** Con el certificado de la aplicación, sin token fijo. */
    public RevocadorCredencialOpenBao(SesionOpenBao sesion) {
        this.baseUrl = null;
        this.token = null;
        this.sesion = sesion;
        this.http = sesion.http();
        this.requestTimeout = sesion.espera();
    }

    @Override
    public void revocar(String leaseId) {
        if (leaseId == null || leaseId.isBlank()) {
            return; // credencial estática: no hay lease
        }
        Integer estado = sesion == null ? pedir(leaseId, SesionOpenBao.Token.fijo(token, baseUrl)) : sesion.con(t -> pedir(leaseId, t));
        if (estado == null || estado >= 300) {
            throw new ProveedorCredencialOpenBao.CredencialOpenBaoException(
                    "OpenBao respondió " + (estado == null ? 403 : estado) + " al revocar un lease");
        }
    }

    /** @return {@code null} si OpenBao no lo permite (403) */
    private Integer pedir(String leaseId, SesionOpenBao.Token t) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(t.base() + "/v1/sys/leases/revoke"))
                    .header("X-Vault-Token", t.valor())
                    .header("Content-Type", "application/json")
                    .timeout(requestTimeout)
                    .PUT(HttpRequest.BodyPublishers.ofString(
                            om.writeValueAsString(Map.of("lease_id", leaseId, "sync", true))))
                    .build();
            int estado = http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (estado >= 500) {
                throw new IOException("OpenBao respondió " + estado);
            }
            return estado == 403 ? null : estado;
        } catch (IOException e) {
            throw new ProveedorCredencialOpenBao.CredencialOpenBaoException("fallo al revocar el lease", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ProveedorCredencialOpenBao.CredencialOpenBaoException("interrumpido al revocar el lease", e);
        }
    }
}
