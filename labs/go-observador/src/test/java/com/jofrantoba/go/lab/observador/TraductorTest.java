package com.jofrantoba.go.lab.observador;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class TraductorTest {
    private static final String MOV = "{'n':0,'op':'I','sc':'public','tb':'tmov01','a':null,'d':{'id':'9','tipo':'07','ncre':'5','ncuo':'2','imp':'350.00','mon':'PEN','fec':'hoy'}}";
    private static final String SALDO = "{'n':1,'op':'U','sc':'public','tb':'tcta02','a':null,'d':{'ncta':'5','sal':'1'}}";
    private static final String CUOTA = "{'n':2,'op':'U','sc':'public','tb':'tcro05','a':null,'d':{'ncre':'5','ncuo':'2','est':'C'}}";

    private static Traductor.Resultado de(String... cambios) {
        return Traductor.traducir(Comun.leer(("{'id':'x','f':'b','p':7,'cambios':[" + String.join(",", cambios) + "]}").replace('\'', '"')));
    }

    @Test
    void tres_cambios_producen_un_pago() {
        var r = de(MOV, SALDO, CUOTA);
        assertEquals(1, r.pagos().size());
        assertEquals("350.00", r.pagos().get(0).get("importe").asText());
        assertEquals("x|0", r.pagos().get(0).get("id").asText());
    }

    @Test
    void patron_incompleto_alerta_y_no_emite() {
        var r = de(MOV, SALDO);
        assertTrue(r.pagos().isEmpty());
        assertEquals("TRADUCCION_INCOMPLETA", r.alerta());
    }

    @Test
    void columna_renombrada_por_el_proveedor_detiene_la_traduccion() {
        var r = de(MOV.replace("'imp'", "'importe'"), SALDO, CUOTA);
        assertTrue(r.pagos().isEmpty());
        assertEquals("ESQUEMA_DESCONOCIDO", r.alerta());
    }

    @Test
    void tabla_homonima_de_otro_esquema_no_produce_un_pago() {
        var r = de(MOV.replace("public", "legado"));
        assertTrue(r.pagos().isEmpty());
        assertEquals(null, r.alerta());
    }
}
