package com.jofrantoba.go.lab.observador;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.postgresql.core.TransactionState;
import org.postgresql.jdbc.PgConnection;

/**
 * Conexion que GO entrega a la aplicacion. Con autocommit, PostgreSQL confirma cada envio como una transaccion:
 * al agregar la consulta del numero en el MISMO envio, ambas comparten transaccion y no hay ida y vuelta adicional.
 */
final class ConexionGo implements InvocationHandler {
    /** Como se atribuye una sentencia con autocommit. */
    enum Auto { NINGUNO, TRANSACCION, JUNTO }

    interface Destino { void emitir(long xid, List<String> sql); }

    private static final String NUMERO = "\n;select pg_current_xact_id_if_assigned()::text"; // el salto cierra un comentario final
    private static final Set<String> ESCRIBEN = Set.of("insert", "update", "delete", "merge", "with", "truncate", "call", "do");
    private static final Set<String> LEEN = Set.of("select", "values", "table");
    private static final Pattern RETURNING = Pattern.compile("\\breturning\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern INICIO = Pattern.compile("^(?:\\s|\\(|;|--[^\\n]*(?:\\n|$)|/\\*.*?\\*/)*([a-zA-Z]*)", Pattern.DOTALL);

    private final Connection real;
    private final PgConnection pg;
    private final CapturaGo.Modo modo;
    private final Auto auto;
    private final boolean lecturas;
    private final Destino destino;
    private final List<String> sql = new ArrayList<>();
    /** Numero de una transaccion que la aplicacion abrio escribiendo "begin" en SQL. */
    private Long abierta;

    private ConexionGo(Connection real, CapturaGo.Modo modo, Auto auto, boolean lecturas, Destino destino) throws SQLException {
        this.real = real;
        this.pg = real.unwrap(PgConnection.class);
        this.modo = modo;
        this.auto = auto;
        this.lecturas = lecturas;
        this.destino = destino;
    }

    static Connection envolver(Connection real, CapturaGo.Modo modo, Auto auto, boolean lecturas, Destino destino) throws SQLException {
        return (Connection) Proxy.newProxyInstance(ConexionGo.class.getClassLoader(), new Class<?>[] {Connection.class},
                new ConexionGo(real, modo, auto, lecturas, destino));
    }

    @Override
    public Object invoke(Object px, Method m, Object[] a) throws Throwable {
        switch (m.getName()) {
            case "createStatement":
                return sentencia(px, (Statement) llamar(real, m, a), Statement.class, null, null, null, false);
            case "prepareStatement":
                String q = (String) a[0];
                Statement s;
                String claves = pideClaves(m, a) ? conClaves(q, a[1]) : null;
                boolean con = auto == Auto.JUNTO && real.getAutoCommit() && anexable(q) && (claves != null || !pideClaves(m, a));
                if (claves != null && con) { // desplazable: asi se pueden contar las filas sin consumirlas
                    s = real.prepareStatement(claves + NUMERO, ResultSet.TYPE_SCROLL_INSENSITIVE, ResultSet.CONCUR_READ_ONLY);
                } else if (con) {
                    Object[] b = a.clone();
                    b[0] = q + NUMERO;
                    s = (Statement) llamar(real, m, b);
                } else {
                    s = (Statement) llamar(real, m, a);
                }
                return sentencia(px, s, PreparedStatement.class, q, con ? m : null, a, con && claves != null);
            case "rollback":
                if (a == null) { // volver a un savepoint no deshace lo anterior
                    sql.clear();
                }
                return llamar(real, m, a);
            case "commit":
                if (real.getAutoCommit()) {
                    return llamar(real, m, a);
                }
                confirmar();
                return null;
            case "setAutoCommit":
                if ((boolean) a[0] && !real.getAutoCommit() && pg.getTransactionState() == TransactionState.OPEN) {
                    confirmar(); // JDBC confirma lo pendiente al activar autocommit
                }
                return llamar(real, m, a);
            default:
                return llamar(real, m, a);
        }
    }

    private static boolean pideClaves(Method m, Object[] a) {
        return a.length == 2 && (m.getParameterTypes()[1] != int.class || (int) a[1] == Statement.RETURN_GENERATED_KEYS);
    }

    /** Con dos sentencias en un envio el driver no separa las claves generadas: se piden aqui. Null si no es seguro hacerlo. */
    private static String conClaves(String q, Object pedido) {
        String v = verbo(q);
        if (!Set.of("insert", "update", "delete").contains(v) || q.contains(";") || RETURNING.matcher(q).find() || pedido instanceof int[]) {
            return null;
        }
        if (!(pedido instanceof String[] cols)) {
            return q + "\nreturning *";
        }
        List<String> l = new ArrayList<>();
        for (String c : cols) {
            l.add('"' + c.replace("\"", "\"\"") + '"');
        }
        return l.isEmpty() ? null : q + "\nreturning " + String.join(", ", l);
    }

    private void confirmar() throws SQLException {
        Long xid = CapturaGo.confirmar(real, modo);
        if (xid != null) {
            destino.emitir(xid, List.copyOf(sql));
        }
        sql.clear();
    }

    private Object sentencia(Object cx, Statement s, Class<?> tipo, String q, Method crear, Object[] args, boolean claves) {
        return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {tipo}, new Sentencia((Connection) cx, s, q, crear, args, claves));
    }

    private boolean anexable(String q) {
        String v = verbo(q);
        return ESCRIBEN.contains(v) || lecturas && LEEN.contains(v);
    }

    static String verbo(String q) {
        var m = INICIO.matcher(q);
        return m.find() ? m.group(1).toLowerCase(Locale.ROOT) : "";
    }

    /** El texto de un Statement trae los valores dentro: no deben salir hacia la auditoria. */
    static String plantilla(String q) {
        return q.replaceAll("'(?:[^']|'')*'", "?").replaceAll("\\b\\d+(?:\\.\\d+)?\\b", "?");
    }

    private static Object llamar(Object o, Method m, Object[] a) throws Throwable {
        try {
            return m.invoke(o, a);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private final class Sentencia implements InvocationHandler {
        private final Connection cx;
        private final String q;             // null si es un Statement
        private final Object[] args;
        private Method crear;               // no nulo mientras la sentencia preparada lleve la consulta del numero
        private Statement st;
        private final Map<Integer, Object[]> valores = new TreeMap<>();
        private final List<String> lote = new ArrayList<>();
        private List<Object> res;           // resultados de la aplicacion, ya sin el del numero
        private int i;
        private final boolean conClaves;
        private ResultSet claves;

        Sentencia(Connection cx, Statement st, String q, Method crear, Object[] args, boolean conClaves) {
            this.cx = cx;
            this.st = st;
            this.q = q;
            this.crear = crear;
            this.args = args;
            this.conClaves = conClaves;
        }

        @Override
        public Object invoke(Object px, Method m, Object[] a) throws Throwable {
            String n = m.getName();
            if (n.startsWith("execute")) {
                res = null;
                claves = null;
                return ejecutar(m, a);
            }
            switch (n) {
                case "getConnection":
                    return cx;
                case "addBatch":
                    sinNumero(); // el driver no admite resultados dentro de un lote
                    lote.add(a == null ? q : plantilla((String) a[0]));
                    break;
                case "getGeneratedKeys":
                    if (claves != null) {
                        return claves;
                    }
                    break;
                case "clearBatch":
                    lote.clear();
                    break;
                case "clearParameters":
                    valores.clear();
                    break;
                case "getResultSet":
                    if (res != null) {
                        return i < res.size() && res.get(i) instanceof ResultSet r ? r : null;
                    }
                    break;
                case "getUpdateCount", "getLargeUpdateCount":
                    if (res != null) {
                        long c = i < res.size() && res.get(i) instanceof Long l ? l : -1;
                        return n.equals("getUpdateCount") ? (Object) (int) c : (Object) c;
                    }
                    break;
                case "getMoreResults":
                    if (res != null) {
                        if (i < res.size() && res.get(i) instanceof ResultSet r && (a == null || (int) a[0] != Statement.KEEP_CURRENT_RESULT)) {
                            r.close();
                        }
                        i++;
                        return i < res.size() && res.get(i) instanceof ResultSet;
                    }
                    break;
                default:
                    if (crear != null && n.startsWith("set") && m.getDeclaringClass() == PreparedStatement.class) {
                        valores.put((Integer) a[0], new Object[] {m, a});
                    }
            }
            return llamar(st, m, a);
        }

        /** Vuelve a preparar la sentencia original; en este driver preparar no viaja a la BD. */
        private void sinNumero() throws Throwable {
            if (crear == null) {
                return;
            }
            Statement s = (Statement) llamar(real, crear, args);
            s.setQueryTimeout(st.getQueryTimeout());
            s.setMaxRows(st.getMaxRows());
            for (Object[] v : valores.values()) {
                llamar(s, (Method) v[0], (Object[]) v[1]);
            }
            st.close();
            st = s;
            crear = null;
        }

        private Object ejecutar(Method m, Object[] a) throws Throwable {
            boolean esLote = m.getName().endsWith("Batch");
            String texto = q != null ? q : esLote ? "" : (String) a[0];
            List<String> dichas = esLote ? List.copyOf(lote) : List.of(q != null ? q : plantilla(texto));
            lote.clear();
            if (!real.getAutoCommit()) {
                sql.addAll(dichas);
                return crear != null ? conNumero(m, a).valor() : llamar(st, m, a);
            }
            boolean escribe = esLote || anexable(texto);
            if (auto == Auto.NINGUNO || !escribe) {
                TransactionState antes = pg.getTransactionState();
                Object r = llamar(st, m, a);
                anotar(null, dichas, antes, verbo(texto));
                return r;
            }
            if (auto == Auto.JUNTO && !esLote && (crear != null || q == null && a.length == 1)) {
                TransactionState antes = pg.getTransactionState();
                Salida r = conNumero(m, a);
                anotar(r.xid(), dichas, antes, "");
                return r.valor(); // si la llamada no correspondia a la sentencia, falla despues de registrar, como el driver
            }
            return enTransaccion(m, a, dichas, esLote);
        }

        private record Salida(Long xid, Object dato, SQLException error) {
            Object valor() throws SQLException {
                if (error != null) {
                    throw error;
                }
                return dato;
            }
        }

        /** Ejecuta con la consulta del numero al final y la aparta de lo que ve la aplicacion. */
        private Salida conNumero(Method m, Object[] a) throws Throwable {
            boolean esRs;
            if (q != null) {
                esRs = ((PreparedStatement) st).execute();
            } else {
                Object[] b = a.clone();
                b[0] = a[0] + NUMERO;
                esRs = (boolean) llamar(st, Statement.class.getMethod("execute", m.getParameterTypes()), b);
            }
            List<Object> l = new ArrayList<>(2);
            while (true) {
                if (esRs) {
                    l.add(st.getResultSet());
                } else {
                    long c = st.getLargeUpdateCount();
                    if (c == -1) { // fin, o un "call", que tampoco trae conteo
                        esRs = st.getMoreResults(Statement.KEEP_CURRENT_RESULT);
                        if (!esRs && st.getLargeUpdateCount() == -1) {
                            break;
                        }
                        l.add(c);
                        continue;
                    }
                    l.add(c);
                }
                esRs = st.getMoreResults(Statement.KEEP_CURRENT_RESULT);
            }
            String x;
            try (ResultSet r = (ResultSet) l.remove(l.size() - 1)) {
                r.next();
                x = r.getString(1);
            }
            if (conClaves) {
                claves = (ResultSet) l.remove(0);
                claves.last();
                l.add(0, (long) claves.getRow());
                claves.beforeFirst();
            }
            res = l;
            i = 0;
            Object uno = l.isEmpty() ? null : l.get(0);
            Long xid = x == null ? null : Long.parseLong(x) & 0xFFFFFFFFL;
            return switch (m.getName()) {
                case "execute" -> new Salida(xid, uno instanceof ResultSet, null);
                case "executeQuery" -> uno instanceof ResultSet ? new Salida(xid, uno, null)
                        : new Salida(xid, null, new SQLException("No results were returned by the query.", "02000"));
                default -> uno instanceof ResultSet ? new Salida(xid, null, new SQLException("A result was returned when none was expected.", "0100E"))
                        : new Salida(xid, m.getName().equals("executeUpdate") ? (Object) (int) (long) (Long) uno : uno, null);
            };
        }

        /** Para lo que no admite la consulta en el mismo envio: una transaccion breve, con una ida y vuelta mas. */
        private Object enTransaccion(Method m, Object[] a, List<String> dichas, boolean esLote) throws Throwable {
            sinNumero();
            if (pg.getTransactionState() != TransactionState.IDLE) { // la aplicacion ya abrio una en SQL: no confirmarla
                TransactionState antes = pg.getTransactionState();
                Object r = llamar(st, m, a);
                try (Statement s = real.createStatement(); ResultSet x = s.executeQuery(NUMERO.substring(2))) {
                    x.next();
                    anotar(x.getString(1) == null ? null : x.getLong(1) & 0xFFFFFFFFL, dichas, antes, "");
                }
                return r;
            }
            if (!esLote) {
                st.setFetchSize(0); // un cursor no sobrevive al commit
            }
            real.setAutoCommit(false);
            try {
                Object r = llamar(st, m, a);
                Long xid = CapturaGo.confirmar(real, CapturaGo.Modo.JUNTO);
                if (xid != null) {
                    destino.emitir(xid, dichas);
                }
                return r;
            } catch (Throwable e) {
                real.rollback();
                throw e;
            } finally {
                real.setAutoCommit(true);
            }
        }
    }

    /** Emite al confirmarse. Si la aplicacion escribio "begin" en SQL, espera a su "commit" y olvida su "rollback". */
    private void anotar(Long xid, List<String> dichas, TransactionState antes, String verbo) {
        TransactionState ahora = pg.getTransactionState();
        if (ahora != TransactionState.IDLE) {
            abierta = xid != null ? xid : abierta;
            if (xid != null) {
                sql.addAll(dichas);
            }
        } else if (antes == TransactionState.IDLE) {
            if (xid != null) {
                destino.emitir(xid, dichas);
            }
        } else {
            if (abierta != null && antes == TransactionState.OPEN && (verbo.equals("commit") || verbo.equals("end"))) {
                destino.emitir(abierta, List.copyOf(sql));
            }
            abierta = null;
            sql.clear();
        }
    }
}
