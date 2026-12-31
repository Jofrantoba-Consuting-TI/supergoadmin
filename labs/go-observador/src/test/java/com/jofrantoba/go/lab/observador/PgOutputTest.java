package com.jofrantoba.go.lab.observador;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class PgOutputTest {
    private final PgOutput dec = new PgOutput(Comun.JSON.createObjectNode().put("f", "b").put("bd", "banco"),
            oid -> Comun.leer("{\"pk\":[\"id\"],\"tipos\":{\"id\":\"bigint\"}}"), true);
    private final ByteBuffer b = ByteBuffer.allocate(8192);

    private void c(String s) {
        b.put(s.getBytes(StandardCharsets.UTF_8)).put((byte) 0);
    }

    private void v(String s) {
        byte[] x = s.getBytes(StandardCharsets.UTF_8);
        b.put((byte) 't').putInt(x.length).put(x);
    }

    private JsonNode leer(char esperado) {
        b.flip();
        // Desplazado: el buffer real no empieza en la posicion 0 del arreglo.
        ByteBuffer d = ByteBuffer.allocate(b.limit() + 7).position(7).slice().put(b).flip();
        b.clear();
        Bytes s = new Bytes().crudo(Bytes.de("{\"x\":1"));
        assertEquals(esperado, dec.leer(d, s));
        return Comun.leer(s.uno('}').toString());
    }

    private void tabla() {
        tabla(9, "public", 1700);
    }

    private void tabla(int oid, String esquema, int tipoImp) {
        b.put((byte) 'R').putInt(oid);
        c(esquema);
        c("t\"1");
        b.put((byte) 'f').putShort((short) 3);
        for (Object[] x : new Object[][] {{"id", 20}, {"txt", 25}, {"imp", tipoImp}}) {
            b.put((byte) 1);
            c((String) x[0]);
            b.putInt((int) x[1]).putInt(-1);
        }
        leer((char) 0);
    }

    @Test
    void escapa_y_conserva_texto_dificil() {
        tabla();
        String dificil = "a\"b\\c\n\t\u0001 ñandú 日本 😀 " + "x".repeat(6000) + "\"";
        b.put((byte) 'I').putInt(9).put((byte) 'N').putShort((short) 3);
        v("-42");
        v(dificil);
        v("NaN");
        JsonNode j = leer('I');
        assertEquals("t\"1", j.get("tb").asText());
        assertTrue(j.get("a").isNull());
        assertEquals(-42, j.get("d").get("id").asLong());
        assertTrue(j.get("d").get("id").isNumber());
        assertEquals(dificil, j.get("d").get("txt").asText());
        assertEquals("NaN", j.get("d").get("imp").asText());
    }

    @Test
    void valor_grande_sin_cambios_toma_el_anterior_o_lo_declara() {
        tabla();
        b.put((byte) 'U').putInt(9).put((byte) 'O').putShort((short) 3);
        v("1");
        v("grande\n");
        b.put((byte) 'n');
        b.put((byte) 'N').putShort((short) 3);
        v("1");
        b.put((byte) 'u');
        v("350.00");
        JsonNode j = leer('U');
        assertEquals("grande\n", j.get("d").get("txt").asText());
        assertTrue(j.get("a").get("imp").isNull());
        assertEquals("350.00", j.get("d").get("imp").asText());

        b.put((byte) 'U').putInt(9).put((byte) 'N').putShort((short) 3);
        v("1");
        b.put((byte) 'u');
        b.put((byte) 'n');
        assertTrue(leer('U').get("d").get("txt").get("sinCambios").asBoolean());
    }

    @Test
    void borrado_trae_solo_el_anterior() {
        tabla();
        b.put((byte) 'D').putInt(9).put((byte) 'O').putShort((short) 3);
        v("7");
        b.put((byte) 'n').put((byte) 'n');
        JsonNode j = leer('D');
        assertEquals(7, j.get("a").get("id").asInt());
        assertTrue(j.get("d").isNull());
    }

    @Test
    void tablas_homonimas_y_versiones_se_distinguen_y_se_describen_una_vez() {
        tabla(9, "public", 1700);
        tabla(8, "legado", 1700);
        tabla(9, "public", 1700); // PostgreSQL reenvia la descripcion sin que haya cambiado
        tabla(9, "public", 25);   // cambio de tipo: version nueva
        assertEquals(3, dec.descripciones.size());
        JsonNode primera = Comun.leer(dec.descripciones.peek()[1]);
        assertEquals("[\"id\"]", primera.get("pk").toString());
        assertEquals("bigint", primera.get("cols").get(0).get("tipo").asText());
        assertEquals("banco", primera.get("bd").asText());
        String ultima = "";
        for (int oid : new int[] {8, 9}) {
            b.put((byte) 'D').putInt(oid).put((byte) 'O').putShort((short) 3);
            v("7");
            b.put((byte) 'n').put((byte) 'n');
            JsonNode j = leer('D');
            assertEquals(oid == 8 ? "legado" : "public", j.get("sc").asText());
            assertEquals("id", j.get("pk").get(0).asText());
            String es = j.get("es").asText();
            assertTrue(dec.descripciones.stream().anyMatch(d -> d[0].equals("b|" + es)));
            assertTrue(!es.equals(ultima) && !es.equals(primera.get("es").asText()));
            ultima = es;
        }
    }

    @Test
    void con_solo_la_clave_anterior_no_se_inventan_nulos() {
        tabla();
        b.put((byte) 'U').putInt(9).put((byte) 'K').putShort((short) 3);
        v("1");
        b.put((byte) 'n').put((byte) 'n').put((byte) 'N').putShort((short) 3);
        v("2");
        b.put((byte) 'u');
        b.put((byte) 'n');
        JsonNode j = leer('U');
        assertEquals("{\"id\":1}", j.get("a").toString());
        assertTrue(j.get("d").get("txt").get("sinCambios").asBoolean());
        assertTrue(j.get("d").get("imp").isNull());
    }

    @Test
    void cambios_de_esquema_con_log_atrasado() {
        java.util.Map<String, JsonNode> previas = new java.util.HashMap<>();
        String[] catalogo = {"{\"pk\":[\"id\"],\"tipos\":{\"id\":\"bigint\",\"v\":\"text\"},\"nums\":{\"id\":1,\"v\":2}}"};
        PgOutput d = new PgOutput(Comun.JSON.createObjectNode().put("f", "b"), oid -> Comun.leer(catalogo[0]), true, previas);
        relacion(d, "id", "v");
        assertTrue(d.cambios.isEmpty());
        // El catalogo ya va dos cambios adelante: la clave se llama idn y v se llama w.
        catalogo[0] = "{\"pk\":[\"idn\"],\"tipos\":{\"idn\":\"bigint\",\"w\":\"text\"},\"nums\":{\"idn\":1,\"w\":2}}";
        relacion(d, "id", "w");
        JsonNode e = Comun.leer(d.cambios.poll()[1]);
        assertEquals("{\"renombre\":[\"v -> w\"]}", e.get("dif").toString());
        assertEquals("[\"id\"]", previas.get("public.t").get("pk").toString());
        relacion(d, "idn", "w");
        assertEquals("{\"renombre\":[\"id -> idn\"],\"pk\":[\"idn\"]}", Comun.leer(d.cambios.poll()[1]).get("dif").toString());
        // Otro lector que solo conoce lo publicado nota el mismo cambio, y volver atras publica de nuevo la version.
        d.descripciones.clear();
        relacion(d, "idn", "w");
        assertTrue(d.cambios.isEmpty() && d.descripciones.isEmpty());
        catalogo[0] = "{\"pk\":[\"idn\"],\"tipos\":{\"idn\":\"bigint\",\"v\":\"text\"},\"nums\":{\"idn\":1,\"v\":3}}";
        relacion(d, "idn", "v");
        assertEquals("{\"agrega\":[\"v\"],\"quita\":[\"w\"]}", Comun.leer(d.cambios.poll()[1]).get("dif").toString());
        assertEquals(1, d.descripciones.size());
    }

    private void relacion(PgOutput d, String... cols) {
        b.put((byte) 'R').putInt(5);
        c("public");
        c("t");
        b.put((byte) 'd').putShort((short) cols.length);
        for (int i = 0; i < cols.length; i++) {
            b.put((byte) 1);
            c(cols[i]);
            b.putInt(i == 0 ? 20 : 25).putInt(-1);
        }
        b.flip();
        d.leer(ByteBuffer.allocate(b.limit()).put(b).flip(), new Bytes());
        b.clear();
    }

    @Test
    void origen_remoto_se_conserva_solo_en_su_transaccion() {
        b.put((byte) 'O').putLong(5);
        c("otro-servidor");
        leer('O');
        assertEquals("otro-servidor", dec.nacioEn);
        b.put((byte) 'B').putLong(1).putLong(2).putInt(3);
        leer('B');
        assertEquals(null, dec.nacioEn);
    }

    @Test
    void numeros_se_escriben_exactos() {
        for (long x : new long[] {0, 9, 10, 99, 100, 4_294_967_295L, Long.MAX_VALUE, -1, Long.MIN_VALUE}) {
            assertEquals(Long.toString(x), new Bytes().numero(x).toString());
        }
    }
}
