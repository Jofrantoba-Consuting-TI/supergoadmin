package com.jofrantoba.go.cp.proceso;

import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.dto.Fuentes;
import com.jofrantoba.go.contracts.puerto.ProveedorCredencial;
import com.jofrantoba.go.contracts.puerto.RepositorioDescriptor;

/**
 * Caso de uso <b>ResolverDatasource</b> (Process, ADR-001). Dada una (empresa, fuente, rol):
 * <ol>
 *   <li>busca el {@link Descriptor} (puerto {@link RepositorioDescriptor});</li>
 *   <li>obtiene una {@link CredencialEfimera} (puerto {@link ProveedorCredencial}, p.ej. OpenBao);</li>
 *   <li>devuelve el {@link PlanConexion} con el que Control-Out abre el pool.</li>
 * </ol>
 * No conoce el motor concreto ni OpenBao: habla por puertos. La identidad del
 * usuario final se propaga despues (S3 · PropagadorIdentidad), no aqui.
 */
public final class ProcesoDatasource {

    private final RepositorioDescriptor repositorio;
    private final ProveedorCredencial proveedor;

    public ProcesoDatasource(RepositorioDescriptor repositorio, ProveedorCredencial proveedor) {
        this.repositorio = repositorio;
        this.proveedor = proveedor;
    }

    public PlanConexion resolver(String empresa, String rol) {
        return resolver(empresa, Fuentes.PRINCIPAL, rol);
    }

    public PlanConexion resolver(String empresa, String fuente, String rol) {
        Descriptor descriptor = repositorio.buscar(empresa, fuente, rol).orElseThrow(
                () -> new DescriptorNoEncontradoException(empresa, Fuentes.rolCalificado(fuente, rol)));
        CredencialEfimera credencial = proveedor.obtener(descriptor);
        return new PlanConexion(descriptor, credencial);
    }
}
