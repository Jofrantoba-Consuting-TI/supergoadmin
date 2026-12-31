package com.jofrantoba.go.contracts.puerto;

import java.util.Set;

/**
 * Puerto: fuente de la política de autorización — qué operaciones permite un rol en una
 * empresa. Solo <b>provee datos</b>; la <b>decisión</b> (¿la operación está permitida?)
 * vive en Process (frontera de confianza única, ADR-001). <b>Default-deny</b>: un rol sin
 * política definida no permite nada.
 */
public interface RepositorioPolitica {

    /** @param rol el de su fuente: {@code lectura}, o {@code rrhh:lectura} fuera de la principal */
    Set<String> operacionesPermitidas(String empresa, String rol);
}
