package com.jofrantoba.go.contracts.puerto;

import java.time.Instant;
import java.util.Optional;

/**
 * Puerto de <b>kill switch</b> (revocación por usuario/empresa). Registra el instante de
 * corte y lo expone; una concesión emitida en o antes del corte queda revocada. El
 * <b>decisor</b> (comparar emisión vs. corte) vive en Process, no aquí (ADR-001).
 *
 * <p>Mecanismo de <b>época</b>: revocar es O(1) e inmediato (no hay que enumerar tokens);
 * resolver consulta el corte. Habilita propagación &lt; 5 s (GO-18).
 */
public interface ListaRevocacion {

    void revocarEmpresa(String empresa, Instant cuando);

    void revocarUsuario(String empresa, String usuarioFinal, Instant cuando);

    Optional<Instant> revocadoEmpresa(String empresa);

    Optional<Instant> revocadoUsuario(String empresa, String usuarioFinal);
}
