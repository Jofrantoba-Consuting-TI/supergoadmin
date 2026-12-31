package com.jofrantoba.go.adaptador.jdbc;

import com.jofrantoba.go.adaptador.cupo.OpcionesCupo;
import com.jofrantoba.go.adaptador.cupo.ParticipanteCupo;
import com.jofrantoba.go.adaptador.rotacion.OpcionesRotacion;
import com.jofrantoba.go.adaptador.transporte.MaterialTlsBd;
import com.jofrantoba.go.adaptador.transporte.ModoTransporte;
import com.jofrantoba.go.adaptador.transporte.TransporteBd;
import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.DefinicionPool;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.dto.Fuentes;
import com.jofrantoba.go.contracts.puerto.FuenteDatosMultiTenant;
import com.jofrantoba.go.contracts.puerto.PropagadorIdentidad;
import com.jofrantoba.go.contracts.puerto.ProveedorCredencial;
import com.jofrantoba.go.contracts.puerto.RepositorioDefinicionPool;
import com.jofrantoba.go.contracts.puerto.RepositorioDescriptor;
import com.jofrantoba.go.contracts.puerto.SoloPruebas;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.pool.HikariPool;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Adaptador Control-Out de {@link FuenteDatosMultiTenant} con <b>pool HikariCP</b> por
 * (empresa, fuente, rol). Cada pool se respalda con {@link FuenteDinamicaDataSource}: las
 * conexiones físicas nuevas toman credenciales dinámicas frescas de OpenBao, de modo
 * que una <b>rotación de raíz</b> no corta las conexiones vivas (T2 · INC-02, SPK-02 P5).
 * La identidad del usuario final se propaga en cada préstamo (fail-closed).
 *
 * <p><b>Vigencia</b>: cada conexión se retira al 70–80 % del TTL de su credencial, antes de que
 * venza. <b>Rotación</b> (con {@link OpcionesRotacion}): al cambiar la generación se crea un pool
 * nuevo, los préstamos pasan a él y el anterior se drena y se cierra; no quedan conexiones suyas.
 *
 * <p><b>Cupo</b> (con {@link OpcionesCupo}): limita las conexiones <b>abiertas</b> de cada base de la empresa sumando
 * todas las réplicas y servicios. Si otro pool espera un lugar, este cierra sus ociosas y, si tiene
 * más que el otro, también alguna al devolverse.
 *
 * <p><b>Definición central</b> (si el repositorio es {@link RepositorioDefinicionPool}): el tamaño sale de la
 * definición, que se relee cada 5 s. Un tamaño nuevo se aplica en caliente; si cambia el destino se pasa a
 * otro pool; si se desactiva, no se presta más. En ambos casos lo que está en curso termina con calma.
 */
public final class FuenteDatosMultiTenantHikari implements FuenteDatosMultiTenant, AutoCloseable {

    private static final String SEP = "\u001f";
    private static final System.Logger LOG = System.getLogger(FuenteDatosMultiTenantHikari.class.getName());

    private final RepositorioDescriptor descriptores;
    private final RepositorioDefinicionPool definiciones; // null = los pools no se definen de forma central
    private final ProveedorCredencial proveedor;
    private final PropagadorIdentidad propagador;
    private final int tamanoPool;
    private final Function<Descriptor, TransporteBd> transporte;
    private final OpcionesRotacion rotacion; // null = sin rotación por generaciones
    private final OpcionesCupo cupo;         // null = sin cupo por empresa
    private volatile boolean soloCifrado;    // modo producción
    private final Set<Pool> conCupo = ConcurrentHashMap.newKeySet(); // incluye los que se están drenando
    private final ScheduledExecutorService pulso;
    private final Map<String, Pool> pools = new ConcurrentHashMap<>();
    private final ScheduledExecutorService vigia;
    private final ExecutorService drenajes;
    private final Map<String, Object> candados = new ConcurrentHashMap<>(); // uno por pool: una base lenta no frena a otra
    private final Set<String> reemplazando = ConcurrentHashMap.newKeySet();
    private volatile boolean cerrada;

    /** Espera total por una conexión, en tramos cortos para pasar al pool nuevo si hay rotación. */
    private static final Duration ESPERA_TOTAL = Duration.ofSeconds(30);
    private static final int LIMPIEZA_MS = 5000;
    private static final long TRAMO_MS = 1000;
    private static final Duration RELEER_DEFINICIONES = Duration.ofSeconds(5);
    /** Vida máxima de una conexión aunque su credencial dure más (valor por defecto de HikariCP). */
    private static final long VIDA_MAXIMA_MS = Duration.ofMinutes(30).toMillis();

    private record Pool(HikariDataSource ds, String empresa, String fuente, String rol, long generacion,
                        ParticipanteCupo cupo, Descriptor descriptor, PropagadorIdentidad propagador) {
        /** Con el que lo conoce el registro de generaciones. */
        String rolCalificado() {
            return Fuentes.rolCalificado(fuente, rol);
        }
    }

    /** Back-compat: canal de BD en claro ({@link ModoTransporte#PLANO}). */
    public FuenteDatosMultiTenantHikari(RepositorioDescriptor descriptores, ProveedorCredencial proveedor,
                                        PropagadorIdentidad propagador, int tamanoPool) {
        this(descriptores, proveedor, propagador, tamanoPool, ModoTransporte.PLANO, null);
    }

    /**
     * @param modoBd     transporte del canal de BD; <i>nacemos seguros</i>: usa
     *                   {@link ModoTransporte#TLS} salvo opt-out explícito por empresa
     * @param materialBd material TLS de ops para la BD; obligatorio en TLS, {@code null} en PLANO
     */
    public FuenteDatosMultiTenantHikari(RepositorioDescriptor descriptores, ProveedorCredencial proveedor,
                                        PropagadorIdentidad propagador, int tamanoPool,
                                        ModoTransporte modoBd, MaterialTlsBd materialBd) {
        this(descriptores, proveedor, propagador, tamanoPool, modoBd, materialBd, null);
    }

    /** @param rotacion participación en la rotación por generaciones; {@code null} la desactiva */
    public FuenteDatosMultiTenantHikari(RepositorioDescriptor descriptores, ProveedorCredencial proveedor,
                                        PropagadorIdentidad propagador, int tamanoPool,
                                        ModoTransporte modoBd, MaterialTlsBd materialBd,
                                        OpcionesRotacion rotacion) {
        this(descriptores, proveedor, propagador, tamanoPool, modoBd, materialBd, rotacion, null);
    }

    /** @param cupo límite de conexiones abiertas por empresa en todo el clúster; {@code null} lo desactiva */
    public FuenteDatosMultiTenantHikari(RepositorioDescriptor descriptores, ProveedorCredencial proveedor,
                                        PropagadorIdentidad propagador, int tamanoPool,
                                        ModoTransporte modoBd, MaterialTlsBd materialBd,
                                        OpcionesRotacion rotacion, OpcionesCupo cupo) {
        this(descriptores, proveedor, propagador, tamanoPool, d -> new TransporteBd(modoBd, materialBd), rotacion, cupo);
    }

    /**
     * Para aplicaciones con varias bases: el transporte se elige <b>por cada una</b>. Si son de motores
     * distintos, el propagador debe ser {@code PropagadorIdentidadMultimotor}.
     */
    public FuenteDatosMultiTenantHikari(RepositorioDescriptor descriptores, ProveedorCredencial proveedor,
                                        PropagadorIdentidad propagador, int tamanoPool,
                                        Function<Descriptor, TransporteBd> transporte,
                                        OpcionesRotacion rotacion, OpcionesCupo cupo) {
        this.cupo = cupo;
        if (cupo == null) {
            this.pulso = null;
        } else {
            this.pulso = Executors.newSingleThreadScheduledExecutor(r -> demonio(r, "go-pulso-cupo"));
            long cada = ParticipanteCupo.PULSO.toMillis();
            pulso.scheduleWithFixedDelay(new PulsoCupo(), cada, cada, TimeUnit.MILLISECONDS);
        }
        this.descriptores = descriptores;
        this.definiciones = descriptores instanceof RepositorioDefinicionPool r ? r : null;
        this.proveedor = proveedor;
        this.propagador = propagador;
        this.tamanoPool = tamanoPool;
        this.transporte = transporte;
        this.rotacion = rotacion;
        if (rotacion == null && definiciones == null) {
            this.vigia = null;
            this.drenajes = null;
        } else {
            this.drenajes = Executors.newCachedThreadPool(r -> demonio(r, "go-drenaje"));
            this.vigia = Executors.newScheduledThreadPool(2, r -> demonio(r, "go-vigia"));
            if (rotacion != null) {
                vigilar(rotacion.intervalo(), this::sincronizar);
            }
            if (definiciones != null) {
                vigilar(RELEER_DEFINICIONES, this::aplicarDefinicion);
            }
        }
    }

    private static Thread demonio(Runnable r, String nombre) {
        Thread t = new Thread(r, nombre);
        t.setDaemon(true);
        return t;
    }

    @Override
    public Connection getConnection(Concesion concesion) {
        String clave = clave(concesion.empresa(), concesion.fuente(), concesion.rol());
        long inicio = System.nanoTime();
        long fin = inicio + ESPERA_TOTAL.toNanos();
        while (true) {
            Pool pool = null;
            try {
                pool = pools.get(clave); // sin bloquear: durante una rotación se sigue sirviendo del actual
                if (pool == null) {
                    pool = crearSiFalta(clave, concesion);
                }
                return prestar(pool, concesion);
            } catch (SQLException | HikariPool.PoolInitializationException e) {
                if (pool != null && pool.cupo() != null && pool.cupo().negado()
                        && System.nanoTime() - inicio >= cupo.espera().toNanos()) {
                    throw pool.cupo().agotado(e);
                }
                if (System.nanoTime() >= fin) {
                    throw new PoolDatosException("no se pudo obtener conexión del pool", e);
                }
                if (rotacion != null && esObsoleta(e)) {
                    reemplazar(clave, this::atrasado); // el pool quedó atrás: pasar al vigente y reintentar
                } else if (pool == null) {
                    throw new PoolDatosException("no se pudo crear el pool", e);
                } else if (pool.ds().isClosed() && pools.get(clave) == pool) {
                    throw new PoolDatosException("la fuente de datos está cerrada", e);
                }
            }
        }
    }

    private static String clave(String empresa, String fuente, String rol) {
        return String.join(SEP, empresa, Fuentes.validar(fuente), rol);
    }

    private Object candado(String clave) {
        return candados.computeIfAbsent(clave, k -> new Object());
    }

    private Pool crearSiFalta(String clave, Concesion c) {
        synchronized (candado(clave)) {
            Pool pool = pools.get(clave);
            if (pool == null) {
                pool = crearPool(c.empresa(), c.fuente(), c.rol());
                pools.put(clave, pool);
            }
            return pool;
        }
    }

    @Override
    public List<String> exigirProduccion() {
        soloCifrado = true;
        List<String> faltan = new ArrayList<>(proveedor.problemasProduccion());
        if (rotacion == null) {
            faltan.add("sin rotación no hay registro de las credenciales en uso ni se revocan al cerrar");
        } else if (rotacion.registro() instanceof SoloPruebas) {
            faltan.add("el registro de credenciales en uso solo lo ve una réplica");
        }
        if (cupo == null) {
            faltan.add("sin cupo nada limita las conexiones abiertas entre réplicas");
        } else {
            Stream.of(cupo.control(), cupo.servidor()).filter(Objects::nonNull).distinct()
                    .flatMap(c -> c.problemasProduccion().stream()).distinct().forEach(faltan::add);
        }
        return faltan;
    }

    private Connection prestar(Pool pool, Concesion concesion) throws SQLException {
        Connection conn = pool.ds().getConnection();
        try {
            // Identidad del usuario final en cada préstamo (sobrescribe cualquier GUC previo).
            Connection lista = pool.propagador().aplicar(conn, concesion);
            return limpiaAlDevolver(lista, conn, pool);
        } catch (RuntimeException e) {
            // Sin esto la conexión quedaría prestada para siempre y ocuparía un lugar del pool.
            pool.ds().evictConnection(conn);
            conn.close();
            throw e;
        }
    }

    /** Al devolverla se limpia la sesión; o se cierra, si otro pool necesita el lugar. */
    private static Connection limpiaAlDevolver(Connection prestada, Connection delPool, Pool pool) {
        AtomicBoolean devuelta = new AtomicBoolean();
        AtomicBoolean expulsada = new AtomicBoolean(); // el pool ya la cerró: HikariCP falla si se le pide otra vez
        return (Connection) Proxy.newProxyInstance(FuenteDatosMultiTenantHikari.class.getClassLoader(),
                new Class<?>[]{Connection.class}, (proxy, metodo, args) -> {
                    if (metodo.getName().equals("close") && devuelta.compareAndSet(false, true)) {
                        boolean cedida = pool.cupo() != null && pool.cupo().otroEspera()
                                && cederSiHaceFalta(delPool, pool, false);
                        expulsada.set(cedida || !limpiar(delPool, pool));
                    }
                    if (metodo.getName().equals("abort") && devuelta.compareAndSet(false, true)) {
                        try {
                            metodo.invoke(delPool, args);
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        } finally {
                            expulsada.set(true); // si no, HikariCP podría prestarla otra vez
                            pool.ds().evictConnection(delPool);
                        }
                        return null;
                    }
                    if (expulsada.get()) {
                        switch (metodo.getName()) {
                            case "close", "abort":
                                return null;
                            case "isClosed":
                                return true;
                            case "isValid":
                                return false;
                            default:
                                if (metodo.getDeclaringClass() != Object.class) {
                                    throw new SQLException("la conexión está cerrada");
                                }
                        }
                    }
                    try {
                        return metodo.invoke(prestada, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /** @return {@code false} si no se pudo dejar como nueva: entonces ya está expulsada del pool */
    private static boolean limpiar(Connection delPool, Pool pool) {
        try {
            if (delPool.isClosed()) {
                return true; // el pool la descarta al cerrarla
            }
            int espera = delPool.getNetworkTimeout();
            delPool.setNetworkTimeout(Runnable::run, LIMPIEZA_MS); // una BD que no responde no retiene a quien devuelve
            if (!delPool.getAutoCommit()) {
                delPool.rollback();
                delPool.setAutoCommit(true);
            }
            pool.propagador().revertir(delPool);
            delPool.setNetworkTimeout(Runnable::run, espera);
            return true;
        } catch (SQLException | RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG, "no se pudo limpiar una sesión; se cierra", e);
            pool.ds().evictConnection(delPool);
            return false;
        }
    }

    /** @return si la conexión se cerró */
    private static boolean cederSiHaceFalta(Connection delPool, Pool pool, boolean ociosa) {
        try {
            if (delPool.isClosed()) {
                return false;
            }
            String permiso = delPool.unwrap(FuenteDinamicaDataSource.ConPermiso.class).permisoCupo();
            if (pool.cupo().debeCeder(permiso, ociosa)) {
                try {
                    if (!delPool.getAutoCommit()) {
                        delPool.rollback(); // como haría HikariCP: hay motores que confirman al cerrar
                    }
                } finally {
                    pool.ds().evictConnection(delPool);
                }
                return true;
            }
        } catch (SQLException e) {
            LOG.log(System.Logger.Level.DEBUG, "conexión dañada al cederla; el pool la descarta", e);
        }
        return false;
    }

    /** Mantiene vigentes los permisos y cede las conexiones que llevan ociosas de un pulso a otro. */
    private final class PulsoCupo implements Runnable {
        private Set<Pool> conOciosas = new HashSet<>();

        @Override
        public void run() {
            Set<Pool> ahora = new HashSet<>();
            for (Pool pool : conCupo) {
                try {
                    pool.cupo().pulso();
                    if (pool.ds().isClosed() || pool.ds().getHikariPoolMXBean().getIdleConnections() == 0) {
                        continue;
                    }
                    ahora.add(pool);
                    if (pool.cupo().otroEspera() && conOciosas.contains(pool)) {
                        try (Connection ociosa = pool.ds().getConnection()) {
                            cederSiHaceFalta(ociosa, pool, true);
                        }
                    }
                } catch (SQLException | RuntimeException e) {
                    LOG.log(System.Logger.Level.DEBUG, "no se pudo ceder una conexión ociosa", e);
                }
            }
            conOciosas = ahora;
        }
    }

    private void cerrarPool(Pool pool) {
        pool.ds().close();
        conCupo.remove(pool);
    }

    private static boolean esObsoleta(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof FuenteDinamicaDataSource.GeneracionObsoletaException) {
                return true;
            }
        }
        return false;
    }

    private void vigilar(Duration cada, Consumer<String> revisar) {
        vigia.scheduleWithFixedDelay(() -> {
            for (String clave : pools.keySet()) {
                try {
                    revisar.accept(clave);
                } catch (RuntimeException e) {
                    // Sigue el pool anterior; se reintenta en el próximo ciclo.
                    LOG.log(System.Logger.Level.WARNING, "no se pudo actualizar un pool", e);
                }
            }
        }, cada.toMillis(), cada.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Aplica lo que haya cambiado en el plano de control. Si no se puede leer, el pool sigue igual. */
    private void aplicarDefinicion(String clave) {
        Pool pool = pools.get(clave);
        if (pool == null) {
            return;
        }
        Optional<DefinicionPool> def = definiciones.definicion(pool.empresa(), pool.fuente(), pool.rol());
        if (def.isEmpty()) {
            if (pools.remove(clave, pool)) {
                retirar(pool);
            }
        } else if (!def.get().descriptor().equals(pool.descriptor())) {
            reemplazarAparte(clave, p -> !def.get().descriptor().equals(p.descriptor()));
        } else {
            pool.ds().getHikariConfigMXBean().setMaximumPoolSize(def.get().tamano());
        }
    }

    private void sincronizar(String clave) {
        reemplazarAparte(clave, this::atrasado);
    }

    private boolean atrasado(Pool pool) {
        return rotacion.registro().actual(pool.empresa(), pool.rolCalificado()) > pool.generacion();
    }

    /** Sin hacer esperar a los demás pools: si una base no responde, solo se retrasa el suyo. */
    private void reemplazarAparte(String clave, Predicate<Pool> atrasado) {
        Pool pool = pools.get(clave);
        if (pool == null || !atrasado.test(pool) || !reemplazando.add(clave)) {
            return;
        }
        try {
            drenajes.execute(() -> {
                try {
                    reemplazar(clave, atrasado);
                } catch (RuntimeException e) {
                    // Sigue el pool anterior; se reintenta en el próximo ciclo.
                    LOG.log(System.Logger.Level.WARNING, "no se pudo pasar a un pool nuevo", e);
                } finally {
                    reemplazando.remove(clave);
                }
            });
        } catch (RejectedExecutionException e) {
            reemplazando.remove(clave); // la fuente se está cerrando
        }
    }

    /**
     * Si el pool está atrasado, crea y prueba uno nuevo, lo publica y drena el anterior en segundo plano.
     * Si el nuevo no abre, el anterior sigue en servicio.
     */
    private void reemplazar(String clave, Predicate<Pool> atrasado) {
        Pool pool;
        synchronized (candado(clave)) {
            pool = pools.get(clave);
            if (pool == null || !atrasado.test(pool)) {
                return;
            }
            Pool nuevo = crearPool(pool.empresa(), pool.fuente(), pool.rol());
            if (definiciones == null) { // conserva el redimensionado
                nuevo.ds().getHikariConfigMXBean().setMaximumPoolSize(
                        pool.ds().getHikariConfigMXBean().getMaximumPoolSize());
            }
            probar(nuevo);
            if (!pools.replace(clave, pool, nuevo)) { // se desactivó mientras tanto
                cerrarPool(nuevo);
                return;
            }
        }
        if (cerrada) { // la fuente se cerró mientras se creaba el pool nuevo
            cerrarPool(pool);
            Pool nuevo = pools.remove(clave);
            if (nuevo != null) {
                cerrarPool(nuevo);
            }
            return;
        }
        retirar(pool);
    }

    private void retirar(Pool pool) {
        try {
            drenajes.execute(() -> drenar(pool));
        } catch (RejectedExecutionException e) {
            cerrarPool(pool);
        }
    }

    /**
     * Cierra las libres ya y las prestadas al devolverse. Cierra a la fuerza lo que quede si lo
     * ordena el plano de control o si vence el tope local (cuando lo hay).
     */
    private void drenar(Pool pool) {
        HikariDataSource ds = pool.ds();
        Duration limite = rotacion == null ? null : rotacion.limiteDrenaje();
        Duration cada = rotacion == null ? RELEER_DEFINICIONES : rotacion.intervalo();
        long inicio = System.nanoTime();
        long consultar = inicio;
        boolean interrumpido = false;
        try {
            do { // se repite: una conexión que se estaba abriendo puede entrar después
                ds.getHikariPoolMXBean().softEvictConnections();
                Thread.sleep(50);
                if (limite != null && System.nanoTime() - inicio >= limite.toNanos()) {
                    break;
                }
                if (System.nanoTime() - consultar >= 0) {
                    if (cierreExigido(pool)) {
                        break;
                    }
                    consultar = System.nanoTime() + cada.toNanos();
                }
            } while (ds.getHikariPoolMXBean().getTotalConnections() > 0);
        } catch (InterruptedException e) {
            interrumpido = true;
        } finally {
            cerrarPool(pool); // antes de restaurar la interrupción: HikariCP espera el cierre de cada conexión
            if (interrumpido) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Con cupo, el pool nuevo no abre nada al crearse: aquí se comprueba que puede, esperando a que
     * el anterior le ceda un lugar si hace falta.
     */
    private void probar(Pool nuevo) {
        if (cupo == null) {
            return;
        }
        long fin = System.nanoTime() + cupo.espera().toNanos();
        while (true) {
            try (Connection c = nuevo.ds().getConnection()) {
                return;
            } catch (SQLException e) {
                if (cerrada || System.nanoTime() >= fin) {
                    cerrarPool(nuevo);
                    throw new PoolDatosException("el pool de la nueva generación no pudo abrir conexión", e);
                }
            }
        }
    }

    private boolean cierreExigido(Pool pool) {
        if (rotacion == null) {
            return false;
        }
        try {
            return rotacion.registro().cierreExigido(pool.empresa(), pool.rolCalificado()) > pool.generacion();
        } catch (RuntimeException e) {
            return false; // registro caído: no se corta nada por no poder preguntar
        }
    }

    /** Fuerza el reciclaje de las conexiones ociosas del pool (p.ej. tras rotar). */
    public void reciclar(String empresa, String rol) {
        reciclar(empresa, Fuentes.PRINCIPAL, rol);
    }

    /** Como la anterior, para una fuente de la empresa. */
    public void reciclar(String empresa, String fuente, String rol) {
        Pool pool = pools.get(clave(empresa, fuente, rol));
        if (pool != null) {
            pool.ds().getHikariPoolMXBean().softEvictConnections();
        }
    }

    /**
     * Cambia <b>en caliente</b> el tamaño máximo del pool de {@code (empresa, rol)} vía
     * {@code HikariConfigMXBean}, <b>sin recrear el pool ni cortar conexiones vivas</b>
     * (ADR-018). Es no-op si ese pool aún no existe (se creará con el tamaño por defecto
     * en su primer uso; redimensiona después). El techo global entre réplicas se gobierna
     * con el <i>cupo</i> ({@link OpcionesCupo}), no aquí. Con definición central manda la definición:
     * lo que se fije aquí dura hasta su próxima lectura.
     *
     * @param nuevoMaximo nuevo tamaño máximo (&ge; 1)
     */
    public void redimensionar(String empresa, String rol, int nuevoMaximo) {
        redimensionar(empresa, Fuentes.PRINCIPAL, rol, nuevoMaximo);
    }

    /** Como la anterior, para una fuente de la empresa. */
    public void redimensionar(String empresa, String fuente, String rol, int nuevoMaximo) {
        if (nuevoMaximo < 1) {
            throw new IllegalArgumentException("el tamaño del pool debe ser >= 1 (fue " + nuevoMaximo + ")");
        }
        Pool pool = pools.get(clave(empresa, fuente, rol));
        if (pool != null) {
            pool.ds().getHikariConfigMXBean().setMaximumPoolSize(nuevoMaximo);
        }
    }

    /** Tamaño máximo actual del pool de {@code (empresa, rol)}; 0 si no existe (observabilidad/ops). */
    public int maximoActual(String empresa, String rol) {
        return maximoActual(empresa, Fuentes.PRINCIPAL, rol);
    }

    /** Como la anterior, para una fuente de la empresa. */
    public int maximoActual(String empresa, String fuente, String rol) {
        Pool pool = pools.get(clave(empresa, fuente, rol));
        return pool == null ? 0 : pool.ds().getHikariConfigMXBean().getMaximumPoolSize();
    }

    private Pool crearPool(String empresa, String fuente, String rol) {
        int tamano = tamanoPool;
        Optional<Descriptor> hallado;
        if (definiciones == null) {
            hallado = descriptores.buscar(empresa, fuente, rol);
        } else {
            Optional<DefinicionPool> def = definiciones.definicion(empresa, fuente, rol);
            tamano = def.map(DefinicionPool::tamano).orElse(tamanoPool);
            hallado = def.map(DefinicionPool::descriptor);
        }
        Descriptor d = hallado.orElseThrow(() -> new NoSuchElementException(
                "sin descriptor para (empresa=" + empresa + ", fuente=" + fuente + ", rol=" + rol + ")"));
        if (!d.fuente().equals(fuente)) { // con otra, la rotación buscaría sus conexiones donde no están
            throw new IllegalStateException("el descriptor " + d.idDescriptor() + " no es de la fuente " + fuente);
        }
        TransporteBd canal = transporte.apply(d);
        if (soloCifrado && canal.modo() != ModoTransporte.TLS) {
            throw new IllegalStateException("en producción no se abre " + empresa + "/" + fuente + " sin TLS");
        }
        PropagadorIdentidad delMotor = propagador.paraMotor(d.motor());
        String calificado = Fuentes.rolCalificado(fuente, rol);
        long generacion = rotacion == null ? 0 : rotacion.registro().actual(empresa, calificado);
        AtomicReference<HikariDataSource> ds = new AtomicReference<>();
        ParticipanteCupo participante = cupo == null ? null : new ParticipanteCupo(cupo, d);
        HikariConfig cfg = new HikariConfig();
        // HikariCP lee maxLifetime justo después de abrir cada conexión: se fija ahí según su TTL.
        // La primera, de comprobación, se abre antes de publicar ds; con minimumIdle=0 no se conserva.
        cfg.setDataSource(new FuenteDinamicaDataSource(d, proveedor, canal.modo(), canal.material(), rotacion, generacion,
                vigencia -> {
                    if (ds.get() != null) {
                        ds.get().getHikariConfigMXBean().setMaxLifetime(vidaMs(vigencia));
                    }
                }, participante, () -> ds.get() != null && !ds.get().isClosed()
                        && ds.get().getHikariPoolMXBean().getThreadsAwaitingConnection() > 0));
        if (cupo != null) {
            cfg.setInitializationFailTimeout(-1); // no gastar un lugar del cupo en la comprobación inicial
        }
        cfg.setConnectionTimeout(cupo == null ? TRAMO_MS
                : Math.clamp(cupo.espera().toMillis(), 250, TRAMO_MS)); // 250 ms: mínimo de HikariCP
        cfg.setMaximumPoolSize(tamano);
        cfg.setMinimumIdle(0);                 // crea conexiones bajo demanda (no pre-calienta con cred vieja)
        cfg.setPoolName("go-" + empresa + "-" + calificado.replace(':', '-'));
        ds.set(new HikariDataSource(cfg));
        Pool pool = new Pool(ds.get(), empresa, fuente, rol, generacion, participante, d, delMotor);
        if (cupo != null) {
            conCupo.add(pool);
        }
        return pool;
    }

    /** 70–80 % del TTL, al azar para que no se renueven todas a la vez. */
    static long vidaMs(Duration vigencia) {
        if (vigencia.isNegative() || vigencia.isZero()) {
            return VIDA_MAXIMA_MS; // el proveedor no informa TTL
        }
        double fraccion = 0.70 + 0.10 * ThreadLocalRandom.current().nextDouble();
        return Math.max(1, Math.min(VIDA_MAXIMA_MS, (long) (vigencia.toMillis() * fraccion)));
    }

    @Override
    public void close() {
        cerrada = true;
        if (vigia != null) {
            vigia.shutdownNow();
            drenajes.shutdownNow(); // interrumpe la espera: cada drenaje cierra su pool y termina
            try {
                vigia.awaitTermination(15, TimeUnit.SECONDS);
                drenajes.awaitTermination(15, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        pools.values().forEach(this::cerrarPool);
        pools.clear();
        if (pulso != null) {
            pulso.shutdownNow();
        }
    }

    public static final class PoolDatosException extends RuntimeException {
        public PoolDatosException(String msg, Throwable causa) {
            super(msg, causa);
        }
    }
}
