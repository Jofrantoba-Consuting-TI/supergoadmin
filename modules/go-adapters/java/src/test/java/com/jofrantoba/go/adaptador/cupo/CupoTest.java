package com.jofrantoba.go.adaptador.cupo;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** CR-G3-9 · Reglas del cupo en memoria (sin Docker). Las mismas se exigen a Valkey en {@link ControlCuposValkeyTest}. */
class CupoTest {

    @Test
    void respeta_el_limite_y_libera() {
        ReglasCupo.respeta_el_limite_y_libera(new ControlCuposEnMemoria(3), "e", 0);
    }

    @Test
    void reparte_entre_participantes() {
        ReglasCupo.reparte_entre_participantes(new ControlCuposEnMemoria(4), "e");
    }

    @Test
    void renovar_vuelve_a_anotar_lo_perdido_y_avisa_del_exceso() {
        var cupos = new ControlCuposEnMemoria(1);
        assertFalse(cupos.renovar("e", "a", List.of("1")));
        assertTrue(cupos.renovar("e", "b", List.of("2")), "dos abiertas con límite 1");
        assertTrue(cupos.ceder("e", "b", "2", false, false), "con exceso se cierra aunque nadie espere");
        assertFalse(cupos.ceder("e", "a", "1", false, false), "ya no hay exceso");
        assertThrows(IllegalArgumentException.class, () -> new ControlCuposEnMemoria(0));
    }

    /** Contrato común a las dos implementaciones. */
    static final class ReglasCupo {

        static void respeta_el_limite_y_libera(ControlCupos c, String e, long graciaMs) {
            assertTrue(c.adquirir(e, "a", "1"));
            assertTrue(c.adquirir(e, "a", "2"));
            assertTrue(c.adquirir(e, "b", "3"));
            assertFalse(c.adquirir(e, "b", "4"), "el 4.º excede el límite");
            assertTrue(c.adquirir(e + "-otra", "a", "5"), "cada empresa tiene su cupo");
            assertEquals(3, c.enUso(e));
            c.liberar(e, "a", "1");
            esperar(graciaMs);
            assertEquals(2, c.enUso(e));
            c.liberar(e, "a", "1");
            assertEquals(2, c.enUso(e), "liberar es idempotente");
            assertTrue(c.adquirir(e, "b", "4"));
        }

        static void reparte_entre_participantes(ControlCupos c, String e) {
            for (int i = 0; i < 4; i++) {
                assertTrue(c.adquirir(e, "a", "a" + i));
            }
            assertFalse(c.ceder(e, "a", "a0", true, true), "nadie espera: no se cede");
            assertFalse(c.adquirir(e, "b", "b0"));
            assertTrue(c.renovar(e, "a", List.of()), "avisa que otro espera");
            assertTrue(c.ceder(e, "a", "a0", false, false), "a tiene 4 y b ninguna");
            assertFalse(c.ceder(e, "a", "a1", false, false), "para un solo lugar pedido basta con una");
            assertEquals(4, c.enUso(e), "sigue contando hasta que la conexión se cierra");
            c.liberar(e, "a", "a0");
            esperar(250);
            assertTrue(c.adquirir(e, "b", "b1"));
            assertFalse(c.adquirir(e, "a", "a4"), "lleno: 3 de a y 1 de b");
            assertFalse(c.ceder(e, "b", "b1", false, false), "b no cede: tiene menos que a");
            assertTrue(c.ceder(e, "b", "b1", true, false), "salvo que esté ociosa");
        }

        private static void esperar(long ms) {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
