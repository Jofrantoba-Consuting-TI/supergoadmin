package com.jofrantoba.go.contracts.dto;

import java.util.Locale;

/**
 * Descriptor de conexion por (empresa, fuente, rol); ver {@link Fuentes}.
 * {@code secretoRef} es una REFERENCIA al secreto (p.ej. ruta en Vault), NUNCA el secreto.
 */
public record Descriptor(
        String idDescriptor,
        String empresa,
        String rol,
        String motor,        // POSTGRESQL | MYSQL | SQLSERVER | ORACLE
        String host,
        int puerto,
        String baseDatos,
        String modoIdentidad, // p.ej. SET_ROLE | PROXY | SET_SESSION_AUTHORIZATION
        String secretoRef,
        String fuente) {

    public Descriptor {
        fuente = Fuentes.validar(fuente);
    }

    /** La base a la que apunta: {@code POSTGRESQL://host:5432/ventas}. Igual en .NET. */
    public String destino() {
        return motor + "://" + host.toLowerCase(Locale.ROOT) + ":" + puerto + "/" + baseDatos;
    }

    /** En la fuente principal. */
    public Descriptor(String idDescriptor, String empresa, String rol, String motor, String host, int puerto,
                      String baseDatos, String modoIdentidad, String secretoRef) {
        this(idDescriptor, empresa, rol, motor, host, puerto, baseDatos, modoIdentidad, secretoRef, Fuentes.PRINCIPAL);
    }
}
