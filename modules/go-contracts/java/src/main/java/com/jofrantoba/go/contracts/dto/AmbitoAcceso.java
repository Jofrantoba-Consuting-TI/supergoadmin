package com.jofrantoba.go.contracts.dto;

/**
 * Lo que una aplicación quiere usar. No incluye qué aplicación es: eso lo comprueba el plano de control en el canal.
 *
 * @param servicio nombre lógico de la base; el plano de control dice qué fuente la atiende en este entorno
 * @param perfil   el rol
 * @param maquina  sin usuario final (procesos por lotes); requiere una concesión propia de ese tipo
 */
public record AmbitoAcceso(String empresa, String servicio, String perfil, boolean maquina) {
}
