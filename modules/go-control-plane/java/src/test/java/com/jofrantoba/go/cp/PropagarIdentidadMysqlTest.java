package com.jofrantoba.go.cp;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadMysql;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** M1 · PropagarIdentidad MySQL — variable de sesión parametrizada, fail-closed. */
class PropagarIdentidadMysqlTest {

    private final PropagadorIdentidadMysql propagador = new PropagadorIdentidadMysql();

    private static Concesion concesion(String usuarioFinal) {
        Instant ahora = Instant.now();
        return new Concesion("c-1", "empresa-a", "lectura", usuarioFinal, ahora, ahora.plusSeconds(900));
    }

    @Test
    void aplica_identidad_en_variable_de_sesion_parametrizada() {
        var cap = new ConexionCaptura();
        propagador.aplicar(cap.conexion(), concesion("ana@empresa-a"));

        assertEquals("SET @go_usuario_final = ?", cap.sqlsPreparados.get(0)); // valor por '?'
        assertEquals("ana@empresa-a", cap.parametros.get(1));
    }

    @Test
    void identidad_maliciosa_es_dato_no_sql() {
        var cap = new ConexionCaptura();
        String malicioso = "x'; drop table t; --";
        propagador.aplicar(cap.conexion(), concesion(malicioso));

        assertEquals("SET @go_usuario_final = ?", cap.sqlsPreparados.get(0));
        assertFalse(cap.sqlsPreparados.get(0).toLowerCase().contains("drop"));
        assertEquals(malicioso, cap.parametros.get(1));
    }

    @Test
    void identidad_vacia_falla_cerrado() {
        var cap = new ConexionCaptura();
        assertThrows(IllegalArgumentException.class, () -> propagador.aplicar(cap.conexion(), concesion("  ")));
    }

    @Test
    void revertir_limpia_la_variable() {
        var cap = new ConexionCaptura();
        propagador.revertir(cap.conexion());
        assertEquals(java.util.List.of("ROLLBACK", "SET @go_usuario_final = NULL"), cap.ejecutados); // sin el driver oficial
    }
}
