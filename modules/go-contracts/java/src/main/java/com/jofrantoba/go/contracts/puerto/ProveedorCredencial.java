package com.jofrantoba.go.contracts.puerto;

import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;

import java.util.List;

/**
 * Puerto: entrega una credencial dinamica efimera para el descriptor dado.
 * Implementacion de referencia: OpenBao/Vault (motor database).
 */
public interface ProveedorCredencial {

    CredencialEfimera obtener(Descriptor descriptor);

    /** Por qué no conviene en producción; vacía = nada que objetar. */
    default List<String> problemasProduccion() {
        return List.of();
    }
}
