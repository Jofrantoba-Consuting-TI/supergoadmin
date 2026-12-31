package com.jofrantoba.go.adaptador.valkey;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.DefinicionPool;
import com.jofrantoba.go.contracts.dto.Descriptor;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** El valor en caché es el mismo, byte a byte, en Java y .NET (el vector se repite en la suite .NET). */
class FormatoDefinicionTest {

    static final String VECTOR = "000000000000000000000000001e676f3a656d70726573612d613a706f6f6c3a727268683a6c6563747572614c"
            + "bb11950b3e74f5b614e18e6acfd7ca88577eb408b5fd6c2aa49b63d49adf748f9f090865265b3bcd54b2451acb"
            + "d960e614df06a1058ddc9d6c74a73e4d9169f35222f5c11826020b33ea16df543e4c333b8fe2bd5dd337319d90";
    private static final byte[] K = "sello-lab-32-bytes-aes256-xxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final String CLAVE = "go:empresa-a:pool:rrhh:lectura";
    private static final DefinicionPool P = new DefinicionPool(new Descriptor("d1", "empresa-a", "lectura", "POSTGRESQL",
            "bd.lab", 5432, "ventas_ñ", "SET_ROLE", "rol-a", "rrhh"), 7);

    @Test
    void sella_igual_que_dotnet_y_vuelve_a_leerse() {
        byte[] raw = RepositorioDefinicionPoolValkey.sellar(K, CLAVE, new byte[12], RepositorioDefinicionPoolValkey.aTexto(P));
        assertEquals(VECTOR, HexFormat.of().formatHex(raw));
        assertEquals(P, RepositorioDefinicionPoolValkey.deTexto(RepositorioDefinicionPoolValkey.abrir(K, CLAVE, raw)));
    }

    @Test
    void un_valor_copiado_de_otra_empresa_no_abre() {
        byte[] raw = HexFormat.of().parseHex(VECTOR);
        assertThrows(RuntimeException.class, () -> RepositorioDefinicionPoolValkey.abrir(K, "go:empresa-b:pool:rrhh:lectura", raw));
    }

    @Test
    void la_concesion_lleva_la_fuente_solo_si_no_es_la_principal() {
        Concesion rrhh = new Concesion("c", "e", "r", "u", Instant.ofEpochMilli(1), Instant.ofEpochMilli(2), "rrhh");
        Concesion principal = new Concesion("c", "e", "r", "u", Instant.ofEpochMilli(1), Instant.ofEpochMilli(2));
        assertEquals("c|e|r|u|1|2|rrhh", new String(MarcoConcesion.serializar(rrhh)).replace('\u001f', '|'));
        assertEquals("c|e|r|u|1|2", new String(MarcoConcesion.serializar(principal)).replace('\u001f', '|'));
        assertEquals(rrhh, MarcoConcesion.deserializar(MarcoConcesion.serializar(rrhh)));
        assertEquals(principal, MarcoConcesion.deserializar(MarcoConcesion.serializar(principal)));
    }
}
