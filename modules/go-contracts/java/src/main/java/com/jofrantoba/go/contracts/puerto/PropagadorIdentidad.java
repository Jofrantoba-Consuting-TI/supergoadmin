package com.jofrantoba.go.contracts.puerto;

import com.jofrantoba.go.contracts.dto.Concesion;

import java.sql.Connection;

/**
 * Puerto: propaga la identidad del usuario final (de la {@link Concesion}) sobre una
 * conexión ya abierta — SET ROLE / SET LOCAL ROLE / proxy auth / GUC para RLS — y la
 * revierte al devolverla al pool.
 *
 * <p>{@code aplicar} devuelve la conexión a usar (puede ser la misma o una decorada).
 * {@code revertir} es <b>obligatorio al devolver</b> la conexión al pool (regla GO-10),
 * para que no herede identidad al siguiente préstamo.
 */
public interface PropagadorIdentidad {

    Connection aplicar(Connection conexion, Concesion concesion);

    /**
     * Deja la sesión como al abrirla: sin transacción, identidad ni otros restos de quien la usó. Si no puede, lanza,
     * y la conexión se cierra en vez de volver al pool.
     */
    void revertir(Connection conexion);

    /** El propagador para un motor. Quien atiende uno solo se devuelve a sí mismo. */
    default PropagadorIdentidad paraMotor(String motor) {
        return this;
    }
}
