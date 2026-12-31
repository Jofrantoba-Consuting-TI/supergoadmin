package com.jofrantoba.go.cp;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadSqlServer;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** N1 · PropagarIdentidad SQL Server — SESSION_CONTEXT parametrizado, fail-closed. */
class PropagarIdentidadSqlServerTest {

    private final PropagadorIdentidadSqlServer propagador = new PropagadorIdentidadSqlServer();

    private static Concesion concesion(String usuarioFinal) {
        Instant ahora = Instant.now();
        return new Concesion("c-1", "empresa-a", "lectura", usuarioFinal, ahora, ahora.plusSeconds(900));
    }

    @Test
    void aplica_identidad_en_session_context_parametrizada() {
        var cap = new ConexionCaptura();
        propagador.aplicar(cap.conexion(), concesion("ana@empresa-a"));

        assertEquals("EXEC sp_set_session_context @key = N'go_usuario_final', @value = ?",
                cap.sqlsPreparados.get(0));
        assertEquals("ana@empresa-a", cap.parametros.get(1));
    }

    @Test
    void identidad_maliciosa_es_dato_no_sql() {
        var cap = new ConexionCaptura();
        String malicioso = "x'; drop table t; --";
        propagador.aplicar(cap.conexion(), concesion(malicioso));

        assertFalse(cap.sqlsPreparados.get(0).toLowerCase().contains("drop"));
        assertEquals(malicioso, cap.parametros.get(1));
    }

    @Test
    void identidad_vacia_falla_cerrado() {
        var cap = new ConexionCaptura();
        assertThrows(IllegalArgumentException.class, () -> propagador.aplicar(cap.conexion(), concesion("  ")));
    }

    @Test
    void revertir_limpia_el_contexto() {
        var cap = new ConexionCaptura();
        propagador.revertir(cap.conexion());
        assertTrue(cap.ejecutados.get(0).contains(
                "EXEC sp_set_session_context @key = N'go_usuario_final', @value = NULL"));
    }
}
