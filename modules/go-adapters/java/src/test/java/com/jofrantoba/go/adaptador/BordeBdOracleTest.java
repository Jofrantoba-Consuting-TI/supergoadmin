package com.jofrantoba.go.adaptador;

import com.jofrantoba.go.adaptador.transporte.BordeBd;
import com.jofrantoba.go.adaptador.transporte.MaterialTlsBd;
import com.jofrantoba.go.adaptador.transporte.ModoTransporte;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Unit del borde de BD para <b>Oracle</b>: PLANO conserva el TCP en claro; TLS cambia el esquema
 * thin a <b>TCPS</b> (el material de confianza —wallet/truststore— lo aporta ops por propiedades,
 * ADR-014). No necesita contenedor.
 */
class BordeBdOracleTest {

    private static final String BASE = "jdbc:oracle:thin:@//pg-lab:1521/ORCLPDB1";

    @Test
    void plano_conserva_tcp_en_claro() {
        assertEquals(BASE, BordeBd.urlConTransporte("ORACLE", BASE, ModoTransporte.PLANO, null));
    }

    @Test
    void tls_cambia_el_esquema_a_tcps() {
        MaterialTlsBd material = MaterialTlsBd.postgres(Path.of("tls/ca.pem")); // marca intención (no silent TLS)
        assertEquals("jdbc:oracle:thin:@tcps://pg-lab:1521/ORCLPDB1",
                BordeBd.urlConTransporte("ORACLE", BASE, ModoTransporte.TLS, material));
    }

    @Test
    void tls_sin_material_falla() {
        assertThrows(IllegalArgumentException.class,
                () -> BordeBd.urlConTransporte("ORACLE", BASE, ModoTransporte.TLS, null));
    }
}
