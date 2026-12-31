package com.jofrantoba.go.lab.observador;

import java.nio.ByteBuffer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Map;
import java.util.Queue;
import java.util.Set;

/**
 * Decodifica el protocolo {@code pgoutput} v1 de PostgreSQL. Sin reglas de auditoria ni de negocio.
 *
 * <p>Para ser rapido no crea un objeto por mensaje: {@link #leer} devuelve el tipo y deja los datos
 * en los campos, validos solo hasta la siguiente llamada. No es seguro entre hilos.
 */
final class PgOutput {
    /** Lo que el log no trae: {@code {"pk":[..],"tipos":{columna:tipo}}} de una tabla, segun el catalogo actual. */
    interface Catalogo {
        JsonNode tabla(int oid);
    }

    private static final class Tabla {
        String nombre;        // esquema.tabla
        byte[] cabeza;        // ,"es":version,"sc":esquema,"tb":tabla,"a":
        byte[][] columnas;    // "columna":   (con la coma inicial desde la segunda)
        boolean[] literal;    // los enteros van sin comillas
    }

    /** Segundos entre 1970 y 2000, origen de tiempos de PostgreSQL. */
    private static final long EPOCA_PG = 946_684_800L * 1_000_000L;
    private static final byte[] NULO = Bytes.de("null");
    private static final byte[] SIN_CAMBIOS = Bytes.de("{\"sinCambios\":true}");
    private static final byte[] DESPUES = Bytes.de(",\"d\":");
    private final Map<Integer, Tabla> tablas = new HashMap<>();
    private final ObjectNode origen;
    private final Catalogo catalogo;
    private final boolean completo;
    private final Set<String> descritas = new HashSet<>();
    /** Ultima descripcion conocida de cada tabla (esquema.tabla), tambien la de antes de un reinicio. */
    private final Map<String, JsonNode> previas;
    /** Cambios de esquema (clave, valor) aun sin publicar. */
    final Queue<String[]> cambios = new ArrayDeque<>();
    /** Descripciones de tabla (clave, valor) aun sin publicar: deben salir junto con el primer cambio que las usa. */
    final Queue<String[]> descripciones = new ArrayDeque<>();
    private Tabla ultima;
    private int ultimoOid = -1;

    long lsn;
    long lsnFin;
    long xid;
    long tsMicros;
    /** Servidor donde nacio la transaccion si llego por replicacion; null si nacio aqui. */
    String nacioEn;
    /** Desde donde empieza en la salida cada valor "antes" (-1 si no vino): resuelve los "sin cambios". */
    private int[] iniAntes = new int[0];
    private int[] finAntes = new int[0];

    /**
     * @param origen   datos fijos de la fuente (motor, version, base), comunes a todas sus tablas
     * @param completo la clave primaria va tambien en cada cambio, no solo en la descripcion de la tabla
     */
    PgOutput(ObjectNode origen, Catalogo catalogo, boolean completo) {
        this(origen, catalogo, completo, new HashMap<>());
    }

    PgOutput(ObjectNode origen, Catalogo catalogo, boolean completo, Map<String, JsonNode> previas) {
        this.previas = previas;
        this.origen = origen;
        this.catalogo = catalogo;
        this.completo = completo;
    }

    /**
     * Devuelve B inicio, O origen remoto, C commit, I/U/D/T cambio, 0 irrelevante. En un cambio agrega a
     * {@code s} {@code ,"es":..,"sc":..,"tb":..,"a":..,"d":..}.
     */
    char leer(ByteBuffer b, Bytes s) {
        char t = (char) b.get();
        switch (t) {
            case 'B':
                lsn = b.getLong();
                tsMicros = b.getLong() + EPOCA_PG;
                xid = Integer.toUnsignedLong(b.getInt());
                nacioEn = null;
                return t;
            case 'O':
                b.getLong();
                nacioEn = textoC(b);
                return t;
            case 'C':
                b.get();
                lsn = b.getLong();
                lsnFin = b.getLong();
                tsMicros = b.getLong() + EPOCA_PG;
                return t;
            case 'R':
                relacion(b);
                return 0;
            case 'I': {
                Tabla x = tabla(b.getInt());
                b.get();
                s.crudo(x.cabeza).crudo(NULO).crudo(DESPUES);
                fila(b, x, s, false, false, false);
                return t;
            }
            case 'U': {
                Tabla x = tabla(b.getInt());
                char k = (char) b.get();
                s.crudo(x.cabeza);
                boolean conAntes = k == 'K' || k == 'O';
                if (conAntes) {
                    fila(b, x, s, true, false, k == 'K');
                    b.get();
                } else {
                    s.crudo(NULO);
                }
                s.crudo(DESPUES);
                fila(b, x, s, false, k == 'O', false); // con 'K' solo llego la clave: del resto no se sabe el valor anterior
                return t;
            }
            case 'D': {
                Tabla x = tabla(b.getInt());
                char k = (char) b.get();
                s.crudo(x.cabeza);
                fila(b, x, s, false, false, k == 'K');
                s.crudo(DESPUES).crudo(NULO);
                return t;
            }
            case 'T': {
                int n = b.getInt();
                b.get();
                StringBuilder nombres = new StringBuilder();
                for (int i = 0; i < n; i++) {
                    nombres.append(i == 0 ? "" : ",").append(tabla(b.getInt()).nombre);
                }
                s.crudo(Bytes.de(",\"es\":null,\"sc\":null,\"tb\":")).texto(nombres.toString()).crudo(Bytes.de(",\"a\":null,\"d\":null"));
                return t;
            }
            default:
                return 0; // tipos y mensajes logicos: no se usan
        }
    }

    private Tabla tabla(int oid) {
        if (oid != ultimoOid) {
            ultima = tablas.get(oid);
            ultimoOid = oid;
        }
        return ultima;
    }

    private void relacion(ByteBuffer b) {
        int oid = b.getInt();
        String esquema = textoC(b);
        String tabla = textoC(b);
        Tabla t = new Tabla();
        t.nombre = esquema + "." + tabla;
        b.get();
        int n = b.getShort();
        JsonNode cat = catalogo.tabla(oid);
        ObjectNode desc = origen.deepCopy().put("sc", esquema).put("tb", tabla);
        JsonNode previa = previas.get(t.nombre);
        Set<String> nombres = new HashSet<>();
        desc.putArray("pk"); // fija el orden; se resuelve al conocer las columnas
        ArrayNode cols = desc.putArray("cols");
        t.columnas = new byte[n][];
        t.literal = new boolean[n];
        for (int i = 0; i < n; i++) {
            b.get();
            Bytes c = new Bytes();
            if (i > 0) {
                c.uno(',');
            }
            String col = textoC(b);
            t.columnas[i] = c.texto(col).uno(':').copia();
            int tipo = b.getInt();
            t.literal[i] = tipo == 20 || tipo == 21 || tipo == 23; // int8, int2, int4
            nombres.add(col);
            ObjectNode c1 = cols.addObject().put("c", col).put("oid", tipo).put("mod", b.getInt());
            // Con log atrasado, el catalogo describe una tabla mas nueva que este cambio: vale lo que se sabia antes.
            JsonNode antes = columna(previa, col, tipo);
            boolean sabida = antes != null && !antes.path("tipo").isNull();
            c1.put("tipo", sabida ? antes.get("tipo").asText() : cat.path("tipos").path(col).asText(null));
            c1.set("num", sabida ? antes.get("num") : cat.path("nums").get(col));
        }
        JsonNode pk = cat.path("pk");
        if (!contiene(nombres, pk) && previa != null && contiene(nombres, previa.get("pk"))) {
            pk = previa.get("pk");
        }
        desc.set("pk", contiene(nombres, pk) ? pk : Comun.JSON.createArrayNode());
        String version = huella(desc.toString());
        Bytes cab = new Bytes().crudo(Bytes.de(",\"es\":")).texto(version).crudo(Bytes.de(",\"sc\":")).texto(esquema)
                .crudo(Bytes.de(",\"tb\":")).texto(tabla);
        if (completo) {
            cab.crudo(Bytes.de(",\"pk\":" + desc.get("pk")));
        }
        t.cabeza = cab.crudo(Bytes.de(",\"a\":")).copia();
        String clave = desc.get("f").asText() + "|" + version;
        boolean distinta = previa != null && !version.equals(previa.get("es").asText());
        if (descritas.add(version) | distinta) { // tambien al volver a una version anterior: la ultima publicada es la vigente
            descripciones.add(new String[] {clave, desc.put("es", version).toString()});
        }
        desc.put("es", version);
        if (distinta) {
            ObjectNode dif = diferencia(previa, desc);
            if (!dif.isEmpty()) {
                cambios.add(new String[] {clave, Comun.JSON.createObjectNode().put("t", "E").put("f", desc.get("f").asText()).put("tb", t.nombre)
                        .put("es", version).put("antes", previa.get("es").asText()).put("p", lsn).set("dif", dif).toString()});
            }
        }
        previas.put(t.nombre, desc);
        tablas.put(oid, t);
        ultimoOid = -1;
        if (iniAntes.length < n) {
            iniAntes = new int[n];
            finAntes = new int[n];
        }
    }

    private static JsonNode columna(JsonNode desc, String nombre, int tipo) {
        for (JsonNode c : desc == null ? Comun.JSON.createArrayNode() : desc.path("cols")) {
            if (c.get("c").asText().equals(nombre) && c.get("oid").asInt() == tipo) {
                return c;
            }
        }
        return null;
    }

    private static boolean contiene(Set<String> nombres, JsonNode pk) {
        if (!pk.isArray()) {
            return false;
        }
        for (JsonNode c : pk) {
            if (!nombres.contains(c.asText())) {
                return false;
            }
        }
        return true;
    }

    /** Que cambio entre dos versiones. Un renombre se reconoce porque la columna conserva su numero. */
    static ObjectNode diferencia(JsonNode antes, JsonNode ahora) {
        Map<String, JsonNode> viejas = new HashMap<>();
        antes.path("cols").forEach(c -> viejas.put(c.get("c").asText(), c));
        ObjectNode r = Comun.JSON.createObjectNode();
        java.util.List<JsonNode> nuevas = new java.util.ArrayList<>();
        for (JsonNode c : ahora.path("cols")) {
            JsonNode v = viejas.remove(c.get("c").asText());
            if (v == null) {
                nuevas.add(c);
            } else if (v.path("num").isNumber() && c.path("num").isNumber() && !v.get("num").equals(c.get("num"))) {
                nuevas.add(c); // mismo nombre, pero otra columna: se quito y se agrego
                viejas.put(c.get("c").asText(), v);
            } else if (v.get("oid").asInt() != c.get("oid").asInt() || v.get("mod").asInt() != c.get("mod").asInt()) {
                r.withArray("tipo").add(c.get("c").asText() + ": " + v.path("tipo").asText() + " -> " + c.path("tipo").asText());
            }
        }
        for (JsonNode c : nuevas) {
            JsonNode v = viejas.values().stream().filter(x -> x.path("num").isNumber() && x.get("num").equals(c.path("num"))).findFirst().orElse(null);
            if (v != null) {
                viejas.remove(v.get("c").asText());
                r.withArray("renombre").add(v.get("c").asText() + " -> " + c.get("c").asText());
            } else {
                r.withArray("agrega").add(c.get("c").asText());
            }
        }
        viejas.keySet().stream().sorted().forEach(c -> r.withArray("quita").add(c));
        if (!antes.path("pk").equals(ahora.path("pk"))) {
            r.set("pk", ahora.get("pk"));
        }
        return r;
    }

    /** La version es la huella del contenido: tras un reinicio sale la misma y republicarla no cambia nada. */
    private static String huella(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Bytes.de(s)), 0, 6);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void fila(ByteBuffer b, Tabla t, Bytes s, boolean guardar, boolean conAntes, boolean soloClave) {
        s.uno('{');
        boolean primera = true;
        byte[] datos = b.array();
        int base = b.arrayOffset();
        int n = b.getShort();
        for (int i = 0; i < n; i++) {
            char k = (char) b.get();
            if (soloClave && k == 'n') {
                continue; // PostgreSQL manda nulo por "no informado", no porque valiera nulo
            }
            byte[] nombre = t.columnas[i];
            int coma = primera && nombre[0] == ',' ? 1 : 0;
            primera = false;
            s.crudo(nombre, coma, nombre.length - coma);
            int ini = s.largo();
            if (k == 'n') {
                s.crudo(NULO);
            } else if (k == 'u') { // valor grande sin cambios: PostgreSQL no lo reenvia
                if (conAntes && iniAntes[i] >= 0) {
                    s.repetir(iniAntes[i], finAntes[i]);
                } else {
                    s.crudo(SIN_CAMBIOS);
                }
            } else {
                int largo = b.getInt();
                int p = b.position();
                if (t.literal[i]) {
                    s.crudo(datos, base + p, largo);
                } else {
                    s.texto(datos, base + p, largo);
                }
                b.position(p + largo);
            }
            if (guardar) {
                iniAntes[i] = k == 'u' ? -1 : ini;
                finAntes[i] = s.largo();
            }
        }
        s.uno('}');
    }

    private static String textoC(ByteBuffer b) {
        int ini = b.position();
        while (b.get() != 0) { /* hasta el cero final */ }
        byte[] v = new byte[b.position() - ini - 1];
        b.get(ini, v);
        return new String(v, StandardCharsets.UTF_8);
    }
}
