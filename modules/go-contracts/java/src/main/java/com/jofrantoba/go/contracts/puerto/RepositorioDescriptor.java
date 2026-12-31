package com.jofrantoba.go.contracts.puerto;

import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.dto.Fuentes;

import java.util.Optional;

/** Puerto: resuelve el descriptor de conexion para una (empresa, fuente, rol). */
public interface RepositorioDescriptor {

    /** En la fuente principal. */
    Optional<Descriptor> buscar(String empresa, String rol);

    /** Quien solo conoce la principal no tiene descriptor para las demás. */
    default Optional<Descriptor> buscar(String empresa, String fuente, String rol) {
        return Fuentes.PRINCIPAL.equals(Fuentes.validar(fuente)) ? buscar(empresa, rol) : Optional.empty();
    }
}
