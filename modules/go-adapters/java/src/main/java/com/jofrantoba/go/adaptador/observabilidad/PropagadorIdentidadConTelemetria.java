package com.jofrantoba.go.adaptador.observabilidad;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.Operacion;
import com.jofrantoba.go.contracts.dto.Resultado;
import com.jofrantoba.go.contracts.puerto.PropagadorIdentidad;
import com.jofrantoba.go.contracts.puerto.PublicadorTelemetria;

import java.sql.Connection;

/**
 * Publica cada vez que se pone la identidad del usuario final en una conexión. Es un evento por préstamo:
 * con mucho tráfico conviene muestrear en el Collector.
 */
public final class PropagadorIdentidadConTelemetria implements PropagadorIdentidad {

    private final PropagadorIdentidad real;
    private final PublicadorTelemetria telemetria;
    private final String motor;

    public PropagadorIdentidadConTelemetria(PropagadorIdentidad real, PublicadorTelemetria telemetria) {
        this(real, telemetria, null);
    }

    private PropagadorIdentidadConTelemetria(PropagadorIdentidad real, PublicadorTelemetria telemetria, String motor) {
        this.real = real;
        this.telemetria = telemetria;
        this.motor = motor;
    }

    @Override
    public Connection aplicar(Connection conexion, Concesion c) {
        long inicio = System.nanoTime();
        Resultado r = Resultado.FAIL_CLOSED;
        try {
            Connection lista = real.aplicar(conexion, c);
            r = Resultado.OK;
            return lista;
        } finally {
            telemetria.anotar(c.empresa(), c.rolCalificado(), Operacion.PROPAGAR_IDENTIDAD, r, motor, inicio);
        }
    }

    @Override
    public void revertir(Connection conexion) {
        real.revertir(conexion);
    }

    @Override
    public PropagadorIdentidad paraMotor(String motor) {
        return new PropagadorIdentidadConTelemetria(real.paraMotor(motor), telemetria, motor);
    }
}
