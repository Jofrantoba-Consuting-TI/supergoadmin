package com.jofrantoba.go.gobierno.proceso;

import com.jofrantoba.go.cp.proceso.AccesoDenegadoException;

import java.util.Set;

/**
 * Persona que administra, según su token del IdP.
 *
 * @param empresa la que gobierna, o {@code *} para todas
 */
public record Actor(String usuario, String empresa, Set<String> roles) {

    public static final String ADMIN = "go-admin";
    public static final String SOLICITANTE = "go-solicitante";
    public static final String APROBADOR = "go-aprobador";
    public static final String AUDITOR = "go-auditor";

    /** Administra OpenBao: puede fabricar la identidad de cualquier aplicación, así que no puede además darle acceso. */
    public static final String ADMIN_OPENBAO = "openbao-admin"; // y openbao-admin-pki, openbao-admin-bd

    void exigirRol(String... alguno) {
        for (String r : alguno) {
            if (roles.contains(r)) {
                return;
            }
        }
        throw new AccesoDenegadoException("hace falta el rol " + String.join(" o ", alguno));
    }

    /** Para conceder: el rol de aprobador, y no administrar OpenBao. */
    void exigirAprobador() {
        exigirRol(APROBADOR);
        if (roles.stream().anyMatch(r -> r.startsWith(ADMIN_OPENBAO))) {
            throw new AccesoDenegadoException("quien administra OpenBao no aprueba accesos");
        }
    }

    void exigirEmpresa(String cual) {
        if (!empresa.equals("*") && !empresa.equals(cual)) {
            throw new AccesoDenegadoException("solo gobierna la empresa " + empresa);
        }
    }

    /** El catálogo es común: lo que lo cambia o lo muestra entero exige gobernar todas las empresas. */
    void exigirTodas() {
        if (!empresa.equals("*")) {
            throw new AccesoDenegadoException("requiere gobernar todas las empresas");
        }
    }
}
