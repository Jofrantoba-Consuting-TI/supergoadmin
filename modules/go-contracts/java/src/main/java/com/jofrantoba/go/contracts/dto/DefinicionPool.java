package com.jofrantoba.go.contracts.dto;

/**
 * Pool de {@code (empresa, fuente, rol)} definido por un administrador en el plano de control.
 *
 * @param tamano conexiones que puede abrir cada réplica; el total del clúster lo limita el cupo
 */
public record DefinicionPool(Descriptor descriptor, int tamano) {

    public DefinicionPool {
        if (tamano < 1) {
            throw new IllegalArgumentException("el tamaño del pool debe ser >= 1 (fue " + tamano + ")");
        }
    }
}
