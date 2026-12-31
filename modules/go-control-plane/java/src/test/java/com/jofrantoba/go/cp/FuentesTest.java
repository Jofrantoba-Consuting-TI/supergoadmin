package com.jofrantoba.go.cp;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEnUso;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.dto.Fuentes;
import com.jofrantoba.go.contracts.puerto.RepositorioDescriptor;
import com.jofrantoba.go.contracts.puerto.TerminadorSesiones;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadMultimotor;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadMysql;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
import com.jofrantoba.go.cp.adaptador.RegistroGeneracionEnMemoria;
import com.jofrantoba.go.cp.adaptador.RepositorioPoliticaEnMemoria;
import com.jofrantoba.go.cp.proceso.AutorizarOperacion;
import com.jofrantoba.go.cp.proceso.DescriptorNoEncontradoException;
import com.jofrantoba.go.cp.proceso.ProgramadorRotacion;
import com.jofrantoba.go.cp.proceso.RotarCredenciales;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Varias bases por empresa: cada fuente tiene su identidad, sus permisos y su rotación. Paridad con .NET. */
class FuentesTest {

    private static Descriptor descriptor(String fuente) {
        return new Descriptor("d", "e", "r", "POSTGRESQL", "h", 1, "bd", "SET_ROLE", "x", fuente);
    }

    private static final RepositorioDescriptor DOS = new RepositorioDescriptor() {
        @Override
        public Optional<Descriptor> buscar(String empresa, String rol) {
            return buscar(empresa, Fuentes.PRINCIPAL, rol);
        }

        @Override
        public Optional<Descriptor> buscar(String empresa, String fuente, String rol) {
            return Optional.of(descriptor(fuente));
        }
    };

    private static final TerminadorSesiones SIN_SESIONES = new TerminadorSesiones() {
        @Override public int terminar(Descriptor d, String usuario) { return 0; }
        @Override public int contar(Descriptor d, String usuario) { return 0; }
        @Override public int terminarHuerfanas(Descriptor d) { return 0; }
    };

    @Test
    void sin_indicarla_es_la_principal_y_los_nombres_se_validan() {
        assertEquals("principal", new Concesion("c", "e", "r", "u", Instant.EPOCH, Instant.EPOCH).fuente());
        assertEquals("principal", descriptor(null).fuente());
        for (String mala : new String[]{"", "Ventas", "a:b", "a b", "a\n", "-a", "x".repeat(64)}) {
            assertThrows(IllegalArgumentException.class, () -> descriptor(mala), mala);
        }
        assertEquals("lectura", Fuentes.rolCalificado("principal", "lectura"));
        assertEquals("rrhh:lectura", Fuentes.rolCalificado("rrhh", "lectura"));
    }

    @Test
    void el_ambito_del_cupo_va_y_vuelve() {
        assertEquals("e", Fuentes.ambitoCupo("e", "principal")); // la clave de siempre
        assertArrayEquals(new String[]{"e", "principal"}, Fuentes.deAmbitoCupo("e"));
        assertArrayEquals(new String[]{"e:x", "rrhh"}, Fuentes.deAmbitoCupo(Fuentes.ambitoCupo("e:x", "rrhh")));
        assertThrows(IllegalArgumentException.class, () -> Fuentes.ambitoCupo("e\u001frrhh", "principal"));
    }

    @Test
    void quien_solo_conoce_la_principal_no_responde_por_otras() {
        RepositorioDescriptor viejo = (e, r) -> Optional.of(descriptor(null));
        assertTrue(viejo.buscar("e", "principal", "r").isPresent());
        assertFalse(viejo.buscar("e", "rrhh", "r").isPresent());
    }

    @Test
    void la_operacion_se_autoriza_por_fuente() {
        var autorizar = new AutorizarOperacion(new RepositorioPoliticaEnMemoria().define("e", "r", "leer"));
        assertTrue(autorizar.permite(new Concesion("c", "e", "r", "u", Instant.EPOCH, Instant.EPOCH), "leer"));
        assertFalse(autorizar.permite(new Concesion("c", "e", "r", "u", Instant.EPOCH, Instant.EPOCH, "rrhh"), "leer"));
    }

    @Test
    void rotar_una_fuente_no_afecta_a_las_demas() {
        var registro = new RegistroGeneracionEnMemoria();
        assertTrue(registro.registrar(new CredencialEnUso("1", "e", "r", 0, "u1", "l1", "rep")));
        assertTrue(registro.registrar(new CredencialEnUso("2", "e", "rrhh:r", 0, "u2", "l2", "rep")));
        var rotacion = new RotarCredenciales(registro, DOS, lease -> { }, SIN_SESIONES, null, Duration.ZERO);

        assertEquals(1, rotacion.enFuente("rrhh").rotar("e", "r").previas());

        assertEquals(0, registro.actual("e", "r"));
        assertTrue(registro.actual("e", "rrhh:r") > 0);
        assertEquals(1, registro.anteriores("e", "r", Long.MAX_VALUE).size());
        assertEquals(0, registro.anteriores("e", "rrhh:r", Long.MAX_VALUE).size());
        var soloPrincipal = new RotarCredenciales(registro, (e, r) -> Optional.of(descriptor(null)), lease -> { },
                SIN_SESIONES, null, Duration.ZERO);
        assertThrows(DescriptorNoEncontradoException.class, () -> soloPrincipal.enFuente("rrhh").rotar("e", "r"));
    }

    @Test
    void la_rotacion_programada_admite_la_fuente() throws InterruptedException {
        var registro = new RegistroGeneracionEnMemoria();
        var rotacion = new RotarCredenciales(registro, DOS, lease -> { }, SIN_SESIONES, null, Duration.ZERO);
        CountDownLatch hecha = new CountDownLatch(1);
        try (var programador = new ProgramadorRotacion(rotacion, registro, (acta, fallo) -> hecha.countDown())) {
            programador.programar("e", "rrhh", "r", Duration.ofMillis(50));
            assertTrue(hecha.await(10, TimeUnit.SECONDS));
        }
        assertTrue(registro.actual("e", "rrhh:r") > 0);
        assertEquals(0, registro.actual("e", "r"));
    }

    @Test
    void cada_motor_usa_su_propagador() {
        var p = new PropagadorIdentidadMultimotor();
        assertInstanceOf(PropagadorIdentidadPostgres.class, p.paraMotor("POSTGRESQL"));
        assertInstanceOf(PropagadorIdentidadMysql.class, p.paraMotor("MYSQL"));
        assertThrows(IllegalArgumentException.class, () -> p.paraMotor("OTRO"));
        assertThrows(UnsupportedOperationException.class, () -> p.aplicar(null, null));
        assertThrows(UnsupportedOperationException.class, () -> p.revertir(null));
        var solo = new PropagadorIdentidadPostgres();
        assertEquals(solo, solo.paraMotor("POSTGRESQL"));
    }
}
