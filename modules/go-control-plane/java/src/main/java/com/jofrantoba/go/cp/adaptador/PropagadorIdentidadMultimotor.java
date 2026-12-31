package com.jofrantoba.go.cp.adaptador;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.puerto.PropagadorIdentidad;

import java.sql.Connection;
import java.util.Map;

/**
 * {@link PropagadorIdentidad} para aplicaciones con bases de <b>varios motores</b>: la fuente de datos toma
 * el que corresponde al motor de cada pool.
 */
public final class PropagadorIdentidadMultimotor implements PropagadorIdentidad {

    private final Map<String, PropagadorIdentidad> porMotor;

    /** PostgreSQL, MySQL, SQL Server y Oracle. */
    public PropagadorIdentidadMultimotor() {
        this(Map.of("POSTGRESQL", new PropagadorIdentidadPostgres(), "MYSQL", new PropagadorIdentidadMysql(),
                "SQLSERVER", new PropagadorIdentidadSqlServer(), "ORACLE", new PropagadorIdentidadOracle()));
    }

    public PropagadorIdentidadMultimotor(Map<String, PropagadorIdentidad> porMotor) {
        this.porMotor = Map.copyOf(porMotor);
    }

    @Override
    public PropagadorIdentidad paraMotor(String motor) {
        PropagadorIdentidad p = porMotor.get(motor);
        if (p == null) {
            throw new IllegalArgumentException("sin propagador de identidad para el motor " + motor);
        }
        return p;
    }

    @Override
    public Connection aplicar(Connection conexion, Concesion concesion) {
        throw sinMotor();
    }

    @Override
    public void revertir(Connection conexion) {
        throw sinMotor();
    }

    private static UnsupportedOperationException sinMotor() {
        return new UnsupportedOperationException("elija antes el motor con paraMotor");
    }
}
