package com.jofrantoba.go.adaptador.transporte;

/**
 * Transporte de una base concreta: con varias fuentes, una puede exigir TLS y otra no tenerlo todavía.
 *
 * @param material obligatorio en TLS, {@code null} en PLANO
 */
public record TransporteBd(ModoTransporte modo, MaterialTlsBd material) {
}
