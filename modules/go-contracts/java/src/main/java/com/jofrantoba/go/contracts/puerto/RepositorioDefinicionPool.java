package com.jofrantoba.go.contracts.puerto;

import com.jofrantoba.go.contracts.dto.DefinicionPool;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.dto.Fuentes;

import java.util.Optional;
import java.util.OptionalLong;

/** Puerto: definiciones de pools administradas de forma central. */
public interface RepositorioDefinicionPool extends RepositorioDescriptor {

    /** Vacío si no existe o si el pool, la fuente o la empresa están desactivados. */
    Optional<DefinicionPool> definicion(String empresa, String fuente, String rol);

    /** Conexiones abiertas que admite esa base sumando roles, servicios y réplicas. */
    OptionalLong limiteConexiones(String empresa, String fuente);

    /** Conexiones abiertas que admite ese servidor sumando todas las empresas; vacío si no se definió. */
    default OptionalLong limiteServidor(String motor, String host, int puerto) {
        return OptionalLong.empty();
    }

    @Override
    default Optional<Descriptor> buscar(String empresa, String rol) {
        return buscar(empresa, Fuentes.PRINCIPAL, rol);
    }

    @Override
    default Optional<Descriptor> buscar(String empresa, String fuente, String rol) {
        return definicion(empresa, fuente, rol).map(DefinicionPool::descriptor);
    }
}
