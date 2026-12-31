package com.jofrantoba.go.adaptador.observabilidad;

import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.dto.Fuentes;
import com.jofrantoba.go.contracts.dto.Operacion;
import com.jofrantoba.go.contracts.dto.Resultado;
import com.jofrantoba.go.contracts.puerto.ProveedorCredencial;
import com.jofrantoba.go.contracts.puerto.PublicadorTelemetria;

/** Publica cada pedido de credencial al gestor de secretos, con el motor y la duración. */
public final class ProveedorCredencialConTelemetria implements ProveedorCredencial {

    private final ProveedorCredencial real;
    private final PublicadorTelemetria telemetria;

    public ProveedorCredencialConTelemetria(ProveedorCredencial real, PublicadorTelemetria telemetria) {
        this.real = real;
        this.telemetria = telemetria;
    }

    @Override
    public java.util.List<String> problemasProduccion() {
        return real.problemasProduccion();
    }

    @Override
    public CredencialEfimera obtener(Descriptor d) {
        long inicio = System.nanoTime();
        Resultado r = Resultado.FAIL_CLOSED;
        try {
            CredencialEfimera c = real.obtener(d);
            r = Resultado.OK;
            return c;
        } finally {
            telemetria.anotar(d.empresa(), Fuentes.rolCalificado(d.fuente(), d.rol()), Operacion.EMITIR_CREDENCIAL,
                    r, d.motor(), inicio);
        }
    }
}
