package com.jofrantoba.go.cp.proceso;

import com.jofrantoba.go.contracts.puerto.ListaRevocacion;

import java.time.Clock;

/**
 * Caso de uso <b>RevocarAcceso</b> (kill switch, T1 · INC-02). Pertenece a <b>Process</b>:
 * registra el corte de revocación por usuario o por empresa y lo deja <b>auditado</b>.
 * Revocar es O(1) e inmediato (época); {@link ProcesoConcesion#resolver} lo respeta.
 */
public final class RevocarAcceso {

    private final ListaRevocacion revocaciones;
    private final ProcesoAuditoria auditoria; // puede ser null: sin auditoría
    private final Clock clock;

    public RevocarAcceso(ListaRevocacion revocaciones) {
        this(revocaciones, null, Clock.systemUTC());
    }

    public RevocarAcceso(ListaRevocacion revocaciones, ProcesoAuditoria auditoria) {
        this(revocaciones, auditoria, Clock.systemUTC());
    }

    public RevocarAcceso(ListaRevocacion revocaciones, ProcesoAuditoria auditoria, Clock clock) {
        this.revocaciones = revocaciones;
        this.auditoria = auditoria;
        this.clock = clock;
    }

    /** Revoca todas las concesiones vigentes de un usuario (emitidas hasta ahora). */
    public void revocarUsuario(String empresa, String usuarioFinal) {
        revocaciones.revocarUsuario(empresa, usuarioFinal, clock.instant());
        if (auditoria != null) {
            auditoria.registrar(empresa, usuarioFinal, "REVOCAR_USUARIO", "concesiones");
        }
    }

    /** Revoca todas las concesiones vigentes de una empresa (kill switch comercial/seguridad). */
    public void revocarEmpresa(String empresa) {
        revocaciones.revocarEmpresa(empresa, clock.instant());
        if (auditoria != null) {
            auditoria.registrar(empresa, "*", "REVOCAR_EMPRESA", "concesiones");
        }
    }
}
