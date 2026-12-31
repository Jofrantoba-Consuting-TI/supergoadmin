package com.jofrantoba.go.cp.adaptador;

import com.jofrantoba.go.contracts.puerto.RepositorioPolitica;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Adaptador Control-Out de {@link RepositorioPolitica} para dev/test: política por
 * (empresa, rol) en memoria. <b>Default-deny</b> (rol sin política → conjunto vacío).
 * En producción lo reemplaza la política del catálogo, sin tocar Process.
 */
public final class RepositorioPoliticaEnMemoria implements RepositorioPolitica {

    private static final String SEP = "\u001f";

    private final Map<String, Set<String>> porRol = new ConcurrentHashMap<>();

    /** Define las operaciones permitidas de un rol (encadenable). */
    public RepositorioPoliticaEnMemoria define(String empresa, String rol, String... operaciones) {
        porRol.put(empresa + SEP + rol, Set.of(operaciones));
        return this;
    }

    @Override
    public Set<String> operacionesPermitidas(String empresa, String rol) {
        return porRol.getOrDefault(empresa + SEP + rol, Set.of());
    }
}
