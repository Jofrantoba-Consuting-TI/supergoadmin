package com.jofrantoba.go.adaptador.observabilidad;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.dto.EventoTelemetria;
import com.jofrantoba.go.contracts.dto.Operacion;
import com.jofrantoba.go.contracts.dto.Resultado;
import com.jofrantoba.go.contracts.puerto.PropagadorIdentidad;
import com.jofrantoba.go.contracts.puerto.ProveedorCredencial;
import com.jofrantoba.go.contracts.puerto.PublicadorTelemetria;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Paridad con DecoradoresTests de .NET. */
class DecoradoresTelemetriaTest {

    private static final Descriptor D = new Descriptor("d", "empresa-a", "lectura", "MYSQL", "h", 1, "b", "SET_ROLE", "ref", "rrhh");
    private static final Concesion C = new Concesion("c", "empresa-a", "lectura", "ana", Instant.now(), Instant.now().plusSeconds(60), "rrhh");

    private final List<EventoTelemetria> eventos = new ArrayList<>();
    private boolean publicadorRoto;
    private boolean realRoto;

    private final PublicadorTelemetria telemetria = e -> {
        if (publicadorRoto) {
            throw new IllegalStateException("sin telemetría");
        }
        eventos.add(e);
    };
    private final ProveedorCredencial credencial = new ProveedorCredencialConTelemetria(d -> {
        fallarSiToca();
        return new CredencialEfimera("u", "s".toCharArray(), "", Instant.now());
    }, telemetria);
    private final PropagadorIdentidad propagador = new PropagadorIdentidadConTelemetria(new PropagadorIdentidad() {
        @Override
        public Connection aplicar(Connection c, Concesion q) {
            fallarSiToca();
            return c;
        }

        @Override
        public void revertir(Connection c) {
        }
    }, telemetria).paraMotor("MYSQL");

    private void fallarSiToca() {
        if (realRoto) {
            throw new UnsupportedOperationException();
        }
    }

    @Test
    void publican_operacion_motor_y_rol_de_la_fuente() {
        credencial.obtener(D);
        propagador.aplicar(null, C);
        assertEquals(List.of(Operacion.EMITIR_CREDENCIAL, Operacion.PROPAGAR_IDENTIDAD),
                eventos.stream().map(EventoTelemetria::operacion).toList());
        for (EventoTelemetria e : eventos) {
            assertEquals(List.of("empresa-a", "rrhh:lectura", "MYSQL", Resultado.OK),
                    List.of(e.empresa(), e.rol(), e.motor(), e.resultado()));
        }
    }

    @Test
    void una_falla_se_publica_como_fail_closed_y_se_propaga() {
        realRoto = true;
        assertThrows(UnsupportedOperationException.class, () -> credencial.obtener(D));
        assertThrows(UnsupportedOperationException.class, () -> propagador.aplicar(null, C));
        assertEquals(List.of(Resultado.FAIL_CLOSED, Resultado.FAIL_CLOSED),
                eventos.stream().map(EventoTelemetria::resultado).toList());
    }

    @Test
    void si_falla_la_telemetria_la_operacion_sigue() {
        publicadorRoto = true;
        assertEquals("u", credencial.obtener(D).usuario());
        propagador.aplicar(null, C);
    }
}
