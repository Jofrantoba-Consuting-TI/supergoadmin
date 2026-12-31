package com.jofrantoba.go.adaptador.jdbc;

import com.jofrantoba.go.adaptador.cupo.ParticipanteCupo;
import com.jofrantoba.go.adaptador.rotacion.OpcionesRotacion;
import com.jofrantoba.go.adaptador.transporte.BordeBd;
import com.jofrantoba.go.adaptador.transporte.MaterialTlsBd;
import com.jofrantoba.go.adaptador.transporte.ModoTransporte;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.CredencialEnUso;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.dto.Fuentes;
import com.jofrantoba.go.contracts.puerto.ProveedorCredencial;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.util.Properties;
import java.util.Set;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * {@link DataSource} que entrega conexiones físicas con una <b>credencial dinámica
 * fresca</b> de OpenBao en cada apertura. Es el respaldo del pool HikariCP: cuando el
 * pool crea una conexión física nueva (p.ej. tras rotar la raíz), toma credenciales
 * nuevas automáticamente, sin cortar las conexiones ya establecidas (SPK-02 P3/P5).
 */
public final class FuenteDinamicaDataSource implements DataSource {

    private static final System.Logger LOG = System.getLogger(FuenteDinamicaDataSource.class.getName());

    private final String jdbcUrl;
    private final Descriptor descriptor;
    private final ProveedorCredencial proveedor;
    private final OpcionesRotacion rotacion;      // null = sin rotación por generaciones
    private final long generacion;
    private final Consumer<Duration> alEmitir;    // recibe la vigencia de cada credencial
    private final ParticipanteCupo cupo;          // null = sin cupo
    private final BooleanSupplier haceFalta;      // ¿alguien sigue esperando una conexión?

    private PrintWriter logWriter;
    private int loginTimeout;

    /** Back-compat: canal en claro ({@link ModoTransporte#PLANO}). */
    public FuenteDinamicaDataSource(Descriptor descriptor, ProveedorCredencial proveedor) {
        this(descriptor, proveedor, ModoTransporte.PLANO, null);
    }

    /**
     * Respalda el pool aplicando la política de transporte de BD: la URL JDBC se endurece (o no)
     * en el borde ({@link BordeBd}) según {@code modo}, sin tocar el {@code Descriptor} ni el núcleo.
     *
     * @param modo     {@link ModoTransporte#TLS} o {@link ModoTransporte#PLANO} para este canal
     * @param material material TLS de ops; obligatorio en TLS, {@code null} en PLANO
     */
    public FuenteDinamicaDataSource(Descriptor descriptor, ProveedorCredencial proveedor,
                                    ModoTransporte modo, MaterialTlsBd material) {
        this(descriptor, proveedor, modo, material, null, 0, vigencia -> { }, null, () -> false);
    }

    /**
     * Variante con rotación: cada conexión física se anota en el registro con su generación y, al
     * cerrarse, revoca su credencial. Si la generación ya no es la vigente, no se abre. Con cupo,
     * además, toma un permiso antes de abrir y lo devuelve después de cerrar.
     */
    FuenteDinamicaDataSource(Descriptor descriptor, ProveedorCredencial proveedor,
                             ModoTransporte modo, MaterialTlsBd material,
                             OpcionesRotacion rotacion, long generacion, Consumer<Duration> alEmitir,
                             ParticipanteCupo cupo, BooleanSupplier haceFalta) {
        this.cupo = cupo;
        this.haceFalta = haceFalta;
        this.rotacion = rotacion;
        this.generacion = generacion;
        this.alEmitir = alEmitir;
        this.descriptor = descriptor;
        this.proveedor = proveedor;
        this.jdbcUrl = BordeBd.urlConTransporte(descriptor.motor(), urlPorMotor(descriptor), modo, material);
    }

    /** URL JDBC por motor (CR-G3-3), misma forma que {@code PlanConexion.jdbcUrl}. */
    static String urlPorMotor(Descriptor d) {
        String host = d.host();
        int puerto = d.puerto();
        String bd = d.baseDatos();
        return switch (d.motor()) {
            case "POSTGRESQL" -> "jdbc:postgresql://" + host + ":" + puerto + "/" + bd;
            case "MYSQL" -> "jdbc:mysql://" + host + ":" + puerto + "/" + bd;
            case "SQLSERVER" -> "jdbc:sqlserver://" + host + ":" + puerto + ";databaseName=" + bd;
            case "ORACLE" -> "jdbc:oracle:thin:@//" + host + ":" + puerto + "/" + bd;
            default -> throw new IllegalArgumentException("motor no soportado: " + d.motor());
        };
    }

    @Override
    public Connection getConnection() throws SQLException {
        if (cupo == null) {
            return conectar(null);
        }
        Lugar lugar = new Lugar(cupo.tomar(haceFalta)); // antes de pedir credencial: no se emite en vano
        Connection cx;
        boolean abrio = false;
        try {
            cx = conectar(lugar);
            abrio = true;
        } finally {
            if (!abrio) {
                lugar.devolver();
            }
        }
        try {
            cupo.abierta(lugar.permiso);
            return cx;
        } catch (RuntimeException e) {
            cx.close(); // devuelve el lugar, o lo deja dudoso
            throw e;
        }
    }

    /** Lo que ocupa una conexión en el cupo. Es dudoso desde que se intenta abrir hasta que consta que no está abierta. */
    private final class Lugar {
        final String permiso;
        boolean dudoso;

        Lugar(String permiso) {
            this.permiso = permiso;
        }

        void devolver() {
            if (dudoso) {
                cupo.dudar(permiso);
            } else {
                cupo.soltar(permiso);
            }
        }
    }

    /** @param lugar su lugar en el cupo, que se devuelve tras cerrar la conexión física; {@code null} = sin cupo */
    private Connection conectar(Lugar lugar) throws SQLException {
        CredencialEfimera cred = proveedor.obtener(descriptor);
        try {
            alEmitir.accept(Duration.between(Instant.now(), cred.expiraEn()));
            if (lugar != null) {
                cupo.abriendo(lugar.permiso, cred.usuario());
            }
            if (rotacion == null) {
                Connection cx = abrir(cred, lugar);
                return lugar == null ? cx : vigilada(cx, () -> { }, lugar);
            }
            CredencialEnUso uso = new CredencialEnUso(UUID.randomUUID().toString(), descriptor.empresa(),
                    Fuentes.rolCalificado(descriptor.fuente(), descriptor.rol()), generacion, cred.usuario(), cred.leaseId(), rotacion.replica(), descriptor.destino());
            registrar(uso);
            try {
                return vigilada(abrir(cred, lugar), () -> liberar(uso), lugar);
            } catch (SQLException | RuntimeException e) {
                liberar(uso);
                throw e;
            }
        } finally {
            cred.limpiar(); // el secreto efímero no permanece en memoria
        }
    }

    private Connection abrir(CredencialEfimera cred, Lugar lugar) throws SQLException {
        if (lugar != null) {
            lugar.dudoso = true;
        }
        try {
            return DriverManager.getConnection(jdbcUrl, propiedades(cred));
        } catch (SQLException e) {
            if (lugar != null && noAbrio(descriptor.motor(), e)) {
                lugar.dudoso = false;
            }
            throw e;
        }
    }

    private Properties propiedades(CredencialEfimera cred) {
        Properties p = new Properties();
        p.setProperty("user", cred.usuario());
        p.setProperty("password", new String(cred.secreto()));
        String marca = Fuentes.marcaSesion(descriptor.empresa(), descriptor.fuente(), descriptor.rol());
        switch (descriptor.motor()) {
            case "POSTGRESQL" -> p.setProperty("ApplicationName", marca);
            case "MYSQL" -> p.setProperty("connectionAttributes", "program_name:" + marca);
            case "SQLSERVER" -> p.setProperty("applicationName", marca);
            default -> p.setProperty("v$session.program", marca);
        }
        return p;
    }

    /** ¿Consta que no quedó una sesión en la BD? Solo si no se llegó al servidor o si este rechazó la entrada. */
    static boolean noAbrio(String motor, SQLException e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof ConnectException || t instanceof UnknownHostException || t instanceof NoRouteToHostException) {
                return true;
            }
            if (t instanceof SQLException s) {
                String estado = String.valueOf(s.getSQLState());
                if (estado.startsWith("28") || Set.of("3D000", "53300", "57P03", "08004").contains(estado)) {
                    return true;
                }
                if (switch (motor) {
                    case "MYSQL" -> Set.of(1040, 1049, 1203, 1226).contains(s.getErrorCode());
                    case "SQLSERVER" -> Set.of(4060, 18456).contains(s.getErrorCode());
                    case "ORACLE" -> Set.of(18, 1017, 12505, 12514, 12516, 12519, 12520, 12541, 28000).contains(s.getErrorCode());
                    default -> false;
                }) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Anota la credencial antes de abrir; si no se puede, la revoca y no abre (fail-closed). */
    private void registrar(CredencialEnUso uso) throws SQLException {
        boolean vigente = false;
        try {
            vigente = rotacion.registro().registrar(uso);
        } finally {
            if (!vigente) {
                revocarSinFallar(uso);
            }
        }
        if (!vigente) {
            throw new GeneracionObsoletaException();
        }
    }

    /** Permite saber, desde la conexión del pool ({@code unwrap}), qué permiso de cupo lleva la física. */
    interface ConPermiso {
        String permisoCupo();
    }

    /** La conexión física avisa una sola vez, al cerrarse o abortarse. */
    private Connection vigilada(Connection real, Runnable alCerrar, Lugar lugar) {
        AtomicBoolean liberada = new AtomicBoolean(false);
        return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class, ConPermiso.class},
                (proxy, metodo, args) -> {
                    if (metodo.getDeclaringClass() == ConPermiso.class) {
                        return lugar == null ? null : lugar.permiso;
                    }
                    boolean cierra = metodo.getName().equals("close") || metodo.getName().equals("abort");
                    if (!cierra || !liberada.compareAndSet(false, true)) {
                        return invocar(real, metodo, args);
                    }
                    boolean consta = false;
                    try {
                        // Los drivers cierran sin quejarse aunque la red esté cortada: que respondiera justo antes es la prueba.
                        boolean respondia = metodo.getName().equals("close") && (lugar == null || !cupo.retiene() || real.isValid(2));
                        Object r = invocar(real, metodo, args);
                        consta = respondia && real.isClosed();
                        return r;
                    } finally {
                        if (lugar != null) { // primero el cupo: revocar puede tardar
                            lugar.dudoso = !consta;
                            lugar.devolver();
                        }
                        alCerrar.run();
                    }
                });
    }

    private static Object invocar(Connection real, Method metodo, Object[] args) throws Throwable {
        try {
            return metodo.invoke(real, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    /**
     * Si la revocación falla, la credencial <b>sigue anotada</b>: así la próxima rotación la
     * encuentra y la corta, en lugar de perderle el rastro.
     */
    private void liberar(CredencialEnUso uso) {
        if (revocarSinFallar(uso)) {
            try {
                rotacion.registro().retirar(uso);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "credencial revocada pero aún anotada en el registro", e);
            }
        }
    }

    private boolean revocarSinFallar(CredencialEnUso uso) {
        try {
            rotacion.revocador().revocar(uso.leaseId());
            return true;
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "no se pudo revocar una credencial de BD", e);
            return false;
        }
    }

    /** La generación del pool ya fue reemplazada: hay que pedir la conexión al pool vigente. */
    static final class GeneracionObsoletaException extends SQLException {
        GeneracionObsoletaException() {
            super("la generación de credenciales ya fue rotada");
        }
    }

    @Override
    public Connection getConnection(String usuario, String clave) throws SQLException {
        throw new SQLFeatureNotSupportedException(
                "GO-08: las credenciales no vienen del llamador");
    }

    @Override
    public PrintWriter getLogWriter() {
        return logWriter;
    }

    @Override
    public void setLogWriter(PrintWriter out) {
        this.logWriter = out;
    }

    @Override
    public void setLoginTimeout(int seconds) {
        this.loginTimeout = seconds;
    }

    @Override
    public int getLoginTimeout() {
        return loginTimeout;
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) {
            return iface.cast(this);
        }
        throw new SQLException("no es envoltura de " + iface);
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) {
        return iface.isInstance(this);
    }
}
