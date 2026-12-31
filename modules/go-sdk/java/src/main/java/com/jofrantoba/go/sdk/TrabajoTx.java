package com.jofrantoba.go.sdk;

import java.sql.Connection;

/**
 * Unidad de trabajo transaccional ejecutada por {@link ClienteGo#enTransaccion}. Recibe la sesión
 * GO y su conexión (identidad propagada, autocommit ya en false); el SDK gestiona commit/rollback y
 * el reintento. Debe ser <b>idempotente</b> (puede re-ejecutarse ante un error transitorio).
 */
@FunctionalInterface
public interface TrabajoTx<T> {
    T ejecutar(SesionGo sesion, Connection conexion) throws Exception;
}
