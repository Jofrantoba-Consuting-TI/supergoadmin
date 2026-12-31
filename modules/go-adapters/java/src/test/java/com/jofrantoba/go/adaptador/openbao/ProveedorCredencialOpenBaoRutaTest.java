package com.jofrantoba.go.adaptador.openbao;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Prueba rápida (sin Docker) del parseo de la referencia de secreto. */
class ProveedorCredencialOpenBaoRutaTest {

    @Test
    void deriva_la_ruta_de_la_referencia() {
        assertEquals("database/creds/rol-empresa-a",
                ProveedorCredencialOpenBao.rutaDesde("openbao:database/creds/rol-empresa-a"));
        assertEquals("database/creds/x",
                ProveedorCredencialOpenBao.rutaDesde("vault:database/creds/x"));
        assertEquals("database/creds/x",
                ProveedorCredencialOpenBao.rutaDesde("database/creds/x"));
        assertEquals("database/creds/x",
                ProveedorCredencialOpenBao.rutaDesde("openbao:/database/creds/x"));
    }

    @Test
    void referencia_vacia_falla() {
        assertThrows(ProveedorCredencialOpenBao.CredencialOpenBaoException.class,
                () -> ProveedorCredencialOpenBao.rutaDesde("  "));
    }
}
