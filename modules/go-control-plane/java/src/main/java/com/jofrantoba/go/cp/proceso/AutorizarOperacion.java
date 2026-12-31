package com.jofrantoba.go.cp.proceso;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.puerto.RepositorioPolitica;

/**
 * Caso de uso <b>AutorizarOperación</b> (T3 · INC-02). Pertenece a <b>Process</b>: es el
 * <b>decisor de acceso</b> (ADR-001 ley #5). Consulta la política del rol (puerto
 * {@link RepositorioPolitica}, solo datos) y decide aquí si la operación está permitida.
 * <b>Default-deny</b>; la <b>negación se audita</b>.
 */
public final class AutorizarOperacion {

    private final RepositorioPolitica politicas;
    private final ProcesoAuditoria auditoria; // puede ser null: sin auditoría

    public AutorizarOperacion(RepositorioPolitica politicas) {
        this(politicas, null);
    }

    public AutorizarOperacion(RepositorioPolitica politicas, ProcesoAuditoria auditoria) {
        this.politicas = politicas;
        this.auditoria = auditoria;
    }

    /** ¿La concesión (su rol) permite la operación? Audita la negación. */
    public boolean permite(Concesion concesion, String operacion) {
        boolean ok = politicas.operacionesPermitidas(concesion.empresa(), concesion.rolCalificado())
                .contains(operacion);
        if (!ok && auditoria != null) {
            auditoria.registrar(concesion.empresa(), concesion.usuarioFinal(),
                    "ACCESO_DENEGADO:" + operacion, concesion.rolCalificado());
        }
        return ok;
    }

    /** Exige la autorización; lanza {@link AccesoDenegadoException} si está denegada. */
    public void exigir(Concesion concesion, String operacion) {
        if (!permite(concesion, operacion)) {
            throw new AccesoDenegadoException(concesion.rolCalificado(), operacion);
        }
    }
}
