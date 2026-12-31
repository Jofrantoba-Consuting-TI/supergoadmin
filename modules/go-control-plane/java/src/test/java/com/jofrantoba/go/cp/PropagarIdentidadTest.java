package com.jofrantoba.go.cp;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.FuenteDatosMultiTenant;
import com.jofrantoba.go.cp.adaptador.FuenteDatosMultiTenantJdbc;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
import com.jofrantoba.go.cp.proceso.ProcesoDatasource;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** S3 · PropagarIdentidad — propagacion RLS parametrizada, fail-closed, y cableado en la fuente. */
class PropagarIdentidadTest {

    private final PropagadorIdentidadPostgres propagador = new PropagadorIdentidadPostgres();

    private static Concesion concesion(String usuarioFinal) {
        Instant ahora = Instant.now();
        return new Concesion("c-1", "empresa-a", "lectura", usuarioFinal, ahora, ahora.plusSeconds(900));
    }

    @Test
    void aplica_identidad_parametrizada_sin_concatenar() {
        var cap = new ConexionCaptura();
        propagador.aplicar(cap.conexion(), concesion("ana@empresa-a"));

        assertEquals(1, cap.sqlsPreparados.size());
        String sql = cap.sqlsPreparados.get(0);
        assertEquals("select set_config(?, ?, false)", sql); // valor va por '?', no en el SQL
        assertEquals("go.usuario_final", cap.parametros.get(1));
        assertEquals("ana@empresa-a", cap.parametros.get(2));
        assertTrue(cap.ejecutados.contains(sql));
    }

    @Test
    void identidad_maliciosa_es_dato_no_sql() {
        var cap = new ConexionCaptura();
        String malicioso = "x'; drop table t; --";
        propagador.aplicar(cap.conexion(), concesion(malicioso));

        // El SQL preparado no cambia; el payload queda como parametro enlazado.
        assertEquals("select set_config(?, ?, false)", cap.sqlsPreparados.get(0));
        assertFalse(cap.sqlsPreparados.get(0).toLowerCase().contains("drop"));
        assertEquals(malicioso, cap.parametros.get(2));
    }

    @Test
    void identidad_vacia_falla_cerrado() {
        var cap = new ConexionCaptura();
        assertThrows(IllegalArgumentException.class, () -> propagador.aplicar(cap.conexion(), concesion("  ")));
    }

    @Test
    void revertir_limpia_el_guc() {
        var cap = new ConexionCaptura();
        propagador.revertir(cap.conexion());
        assertTrue(cap.ejecutados.get(0).contains("RESET ALL")); // incluye go.usuario_final
    }

    @Test
    void la_fuente_de_datos_propaga_al_abrir() {
        var cap = new ConexionCaptura();
        Descriptor d = new Descriptor("desc-1", "empresa-a", "lectura", "POSTGRESQL",
                "pg-host", 5432, "appdb", "SET_ROLE", "openbao:database/creds/x");
        ProcesoDatasource svc = new ProcesoDatasource(
                (e, r) -> Optional.of(d),
                desc -> new com.jofrantoba.go.contracts.dto.CredencialEfimera(
                        "v-token", "efimera".toCharArray(), "lease-1", Instant.now().plusSeconds(900)));

        FuenteDatosMultiTenant fuente = new FuenteDatosMultiTenantJdbc(
                svc, (url, user, secreto) -> cap.conexion(), propagador);

        fuente.getConnection(concesion("ana@empresa-a"));

        assertTrue(cap.ejecutados.stream().anyMatch(s -> s.contains("set_config")),
                "la fuente debe propagar la identidad tras abrir");
        assertEquals("ana@empresa-a", cap.parametros.get(2));
    }
}
