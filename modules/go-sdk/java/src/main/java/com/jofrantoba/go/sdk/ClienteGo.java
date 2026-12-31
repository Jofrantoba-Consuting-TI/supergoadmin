package com.jofrantoba.go.sdk;

import com.jofrantoba.go.contracts.dto.AmbitoAcceso;
import com.jofrantoba.go.contracts.dto.Autorizacion;
import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.Fuentes;
import com.jofrantoba.go.contracts.dto.IdentidadVerificada;
import com.jofrantoba.go.contracts.dto.Operacion;
import com.jofrantoba.go.contracts.dto.Resultado;
import com.jofrantoba.go.contracts.puerto.ClienteGobierno;
import com.jofrantoba.go.contracts.puerto.CupoAgotado;
import com.jofrantoba.go.contracts.puerto.FuenteDatosMultiTenant;
import com.jofrantoba.go.contracts.puerto.PublicadorTelemetria;
import com.jofrantoba.go.contracts.puerto.VerificadorIdentidad;
import com.jofrantoba.go.cp.proceso.AccesoDenegadoException;
import com.jofrantoba.go.cp.proceso.AutorizarOperacion;
import com.jofrantoba.go.cp.proceso.ProcesoAuditoria;
import com.jofrantoba.go.cp.proceso.ProcesoConcesion;
import com.jofrantoba.go.cp.proceso.ResultadoEmision;
import com.jofrantoba.go.cp.proceso.RevocarAcceso;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Fachada embebible del Método GO (G1 · SDK embebido). Empaqueta el <b>flujo rector</b> en una
 * sola API para la aplicación: emitir concesión → obtener conexión <b>sin credenciales</b> y con
 * identidad del usuario final propagada (GO-08/GO-10) → auditar. La app presenta solo
 * {@code (empresa, rol, usuarioFinal)}; nunca maneja usuario/clave de BD.
 *
 * <p><b>Con {@link Builder#verificador}</b> la app presenta el token del IdP y un rol: empresa y usuario
 * salen del token ya verificado, y los métodos que los reciben como texto quedan deshabilitados.
 *
 * <p>Los adaptadores Control-Out (registro, fuente de datos, auditoría, política, revocación) se
 * inyectan por el {@link Builder}: el SDK no impone infraestructura.</p>
 *
 * <p><b>Con {@link Builder#gobierno}</b>, además, la aplicación misma debe tener una concesión aprobada. Donde los
 * métodos dicen {@code fuente} se indica entonces el <b>servicio</b>: el plano de control decide qué base lo atiende.
 *
 * <p>En producción se construye con {@link Builder#construirParaProduccion}, que falla si falta alguna de las
 * protecciones y vigila las sesiones abiertas.
 */
public final class ClienteGo implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(ClienteGo.class.getName());

    /** Lo que se publica como empresa cuando el token no permitió saberla. */
    private static final String SIN_EMPRESA = "desconocida";

    private final ProcesoConcesion concesiones;
    private final FuenteDatosMultiTenant fuente;
    private final ProcesoAuditoria auditoria;      // nullable
    private final AutorizarOperacion autorizador;  // nullable
    private final RevocarAcceso revocador;         // nullable
    private final VerificadorIdentidad verificador; // nullable
    private final PublicadorTelemetria telemetria; // nullable
    private final Autorizaciones autorizaciones; // null = no se comprueba qué aplicación es
    private final ScheduledExecutorService vigia;  // null = no se vigilan las sesiones abiertas
    private final Set<SesionGo> abiertas = ConcurrentHashMap.newKeySet();

    private ClienteGo(Builder b) {
        this.concesiones = b.concesiones;
        this.fuente = b.fuente;
        this.auditoria = b.auditoria;
        this.autorizador = b.autorizador;
        this.revocador = b.revocador;
        this.verificador = b.verificador;
        this.telemetria = b.telemetria;
        this.autorizaciones = b.gobierno == null ? null : new Autorizaciones(b.gobierno);
        if (b.vigilancia == null) {
            this.vigia = null;
        } else {
            this.vigia = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("go-sesiones").factory());
            long cada = b.vigilancia.toMillis();
            vigia.scheduleWithFixedDelay(this::cortarNoVigentes, cada, cada, TimeUnit.MILLISECONDS);
        }
    }

    /** Las sesiones abiertas que vencieron, se revocaron o perdieron la autorización dejan de servir, aunque estén en uso. */
    private void cortarNoVigentes() {
        if (autorizaciones != null) {
            autorizaciones.renovar();
        }
        for (SesionGo s : abiertas) {
            try {
                Concesion c = s.concesion();
                if (!c.expiraEn().isAfter(Instant.now())) {
                    s.cortar("vencida");
                } else if (concesiones.revocado(c.empresa(), c.usuarioFinal(), c.emitidaEn())) {
                    s.cortar("revocada");
                } else if (!s.autorizada()) {
                    s.cortar("sin_autorizacion");
                }
            } catch (RuntimeException e) { // sin lista de revocación queda el vencimiento; se reintenta en el próximo ciclo
                LOG.log(System.Logger.Level.WARNING, "no se pudo comprobar o auditar una sesión abierta", e);
            }
        }
    }

    /** Deja de vigilar las sesiones. No cierra la fuente de datos, que es de quien la creó. */
    @Override
    public void close() {
        if (vigia != null) {
            vigia.shutdownNow();
        }
    }

    /**
     * Abre una sesión para {@code (empresa, rol, usuarioFinal)}: emite la concesión, obtiene una
     * conexión del pool con la identidad ya propagada y audita la apertura. El secreto de BD nunca
     * cruza la frontera hacia la app.
     */
    public SesionGo abrirSesion(String empresa, String rol, String usuarioFinal, Duration ttl) {
        return abrirSesion(empresa, Fuentes.PRINCIPAL, rol, usuarioFinal, ttl);
    }

    /** Como la anterior, en una {@code fuente} (base de datos) de la empresa; ver {@link Fuentes}. */
    public SesionGo abrirSesion(String empresa, String fuente, String rol, String usuarioFinal, Duration ttl) {
        exigirSinVerificador();
        return abrir(empresa, fuente, rol, usuarioFinal, () -> ttl);
    }

    /**
     * Abre una sesión <b>sin usuario final</b>, para procesos por lotes. Requiere {@link Builder#gobierno} y una concesión
     * de tipo {@code machine}; en la base y en la auditoría figura el componente: {@code workload:tiendapay/conciliacion}.
     */
    public SesionGo abrirSesionMaquina(String empresa, String servicio, String perfil, Duration ttl) {
        AmbitoAcceso ambito = new AmbitoAcceso(empresa, servicio, perfil, true);
        if (autorizaciones == null) {
            throw new IllegalStateException("gobierno no configurado en el ClienteGo");
        }
        return abrir(ambito, () -> "workload:" + autorizaciones.exigir(ambito).workload(), () -> ttl);
    }

    /** Como {@link #enTransaccion}, sin usuario final; ver {@link #abrirSesionMaquina}. */
    public <T> T enTransaccionMaquina(String empresa, String servicio, String perfil, Duration ttl, TrabajoTx<T> trabajo,
                                      PoliticaReintento politica) {
        return reintentar(() -> abrirSesionMaquina(empresa, servicio, perfil, ttl), trabajo, politica);
    }

    /**
     * Abre una sesión para quien indique el token del IdP, si tiene el {@code rol}. No dura más que el
     * token, y uno emitido antes de una revocación (GO-18) se rechaza.
     *
     * @throws VerificadorIdentidad.IdentidadRechazadaException si el token no es válido
     * @throws AccesoDenegadoException si no tiene el rol o fue revocado
     */
    public SesionGo abrirSesionConToken(String tokenIdp, String rol, Duration ttl) {
        return abrirSesionConToken(tokenIdp, Fuentes.PRINCIPAL, rol, ttl);
    }

    /**
     * Como la anterior, en una {@code fuente} (base de datos) de la empresa. Fuera de la principal, el token
     * debe traer el rol <b>de esa fuente</b>: {@code rrhh:lectura}. Tener {@code lectura} no basta.
     */
    public SesionGo abrirSesionConToken(String tokenIdp, String fuente, String rol, Duration ttl) {
        IdentidadVerificada quien = identificar(tokenIdp, fuente, rol);
        return abrir(quien, fuente, rol, ttl);
    }

    private SesionGo abrir(IdentidadVerificada quien, String fuente, String rol, Duration ttl) {
        return abrir(quien.empresa(), fuente, rol, quien.usuario(), () -> {
            if (concesiones.revocado(quien.empresa(), quien.usuario(), quien.emitidaEn())) {
                throw denegar(quien, Fuentes.rolCalificado(fuente, rol), "el acceso fue revocado");
            }
            Duration resta = Duration.between(Instant.now(), quien.expiraEn());
            if (!resta.isPositive()) {
                throw new VerificadorIdentidad.IdentidadRechazadaException("el token de identidad venció", null);
            }
            return ttl.compareTo(resta) < 0 ? ttl : resta;
        });
    }

    private IdentidadVerificada identificar(String tokenIdp, String fuente, String rol) {
        if (verificador == null) {
            throw new IllegalStateException("verificador de identidad no configurado en el ClienteGo");
        }
        String exigido = Fuentes.rolCalificado(fuente, rol);
        long inicio = System.nanoTime();
        String empresa = SIN_EMPRESA;
        try {
            IdentidadVerificada quien = verificador.verificar(tokenIdp);
            empresa = quien.empresa();
            if (!quien.roles().contains(exigido)) {
                throw denegar(quien, exigido, "el usuario no tiene el rol pedido");
            }
            return quien;
        } catch (RuntimeException e) {
            anotar(empresa, exigido, Operacion.RESOLVER_CONCESION, e, inicio);
            throw e;
        }
    }

    private <T> T medir(String empresa, String rol, Operacion operacion, Supplier<T> trabajo) {
        long inicio = System.nanoTime();
        try {
            T r = trabajo.get();
            anotar(empresa, rol, operacion, Resultado.OK, inicio);
            return r;
        } catch (RuntimeException e) {
            anotar(empresa, rol, operacion, e, inicio);
            throw e;
        }
    }

    private void anotar(String empresa, String rol, Operacion operacion, RuntimeException e, long inicio) {
        boolean sinCupo = e instanceof CupoAgotado;
        boolean denegado = sinCupo || e instanceof AccesoDenegadoException
                || e instanceof VerificadorIdentidad.IdentidadRechazadaException;
        anotar(empresa, rol, sinCupo ? Operacion.CUPO : operacion,
                denegado ? Resultado.DENEGADO : Resultado.FAIL_CLOSED, inicio);
    }

    private void anotar(String empresa, String rol, Operacion operacion, Resultado resultado, long inicio) {
        if (telemetria != null) {
            telemetria.anotar(empresa, rol, operacion, resultado, null, inicio);
        }
    }

    private AccesoDenegadoException denegar(IdentidadVerificada quien, String rol, String motivo) {
        if (auditoria != null) {
            auditoria.registrar(quien.empresa(), quien.usuario(), "SESION_DENEGADA", rol);
        }
        return new AccesoDenegadoException(motivo);
    }

    private void exigirSinVerificador() {
        if (verificador != null) {
            throw new IllegalStateException("con verificador de identidad la sesión se abre con el token del IdP");
        }
    }

    private SesionGo abrir(String empresa, String fuente, String rol, String usuarioFinal, Supplier<Duration> ttl) {
        return abrir(new AmbitoAcceso(empresa, fuente, rol, false), () -> usuarioFinal, ttl);
    }

    private SesionGo abrir(AmbitoAcceso ambito, Supplier<String> usuario, Supplier<Duration> ttl) {
        String empresa = ambito.empresa();
        String rol = ambito.perfil();
        String calificado = Fuentes.rolCalificado(ambito.servicio(), rol);
        Autorizacion a = autorizaciones == null ? null
                : medir(empresa, calificado, Operacion.RESOLVER_CONCESION, () -> autorizarAplicacion(ambito, usuario));
        String usuarioFinal = usuario.get();
        ResultadoEmision emision = medir(empresa, calificado, Operacion.RESOLVER_CONCESION, () -> concesiones.emitir(
                empresa, a == null ? ambito.servicio() : a.fuente(), rol, usuarioFinal, a == null ? ttl.get() : acotar(ttl.get(), a)));
        Concesion c = emision.concesion();
        Connection conexion = medir(empresa, calificado, Operacion.ABRIR_POOL,
                () -> this.fuente.getConnection(c)); // GO-08 + identidad propagada
        if (auditoria != null) {
            try {
                auditoria.registrar(empresa, usuarioFinal, "ABRIR_SESION", c.rolCalificado());
            } catch (RuntimeException e) { // sin rastro no hay sesión; la conexión no se pierde
                try {
                    conexion.close();
                } catch (SQLException alCerrar) {
                    e.addSuppressed(alCerrar);
                }
                throw e;
            }
        }
        Supplier<Autorizacion> actual = a == null ? null : () -> autorizaciones.vigente(ambito);
        SesionGo s = new SesionGo(emision.tokenOpaco(), c, conexion, a == null ? autorizador : segun(actual), auditoria,
                abiertas::remove, a, actual);
        if (vigia != null) {
            abiertas.add(s);
        }
        return s;
    }

    private Autorizacion autorizarAplicacion(AmbitoAcceso ambito, Supplier<String> usuario) {
        try {
            return autorizaciones.exigir(ambito);
        } catch (AccesoDenegadoException e) {
            if (auditoria != null) {
                auditoria.registrar(ambito.empresa(), ambito.maquina() ? "workload" : usuario.get(), "APLICACION_DENEGADA",
                        Fuentes.rolCalificado(ambito.servicio(), ambito.perfil()));
            }
            throw e;
        }
    }

    private static Duration acotar(Duration ttl, Autorizacion a) {
        Duration resta = Duration.between(Instant.now(), a.concesionExpira());
        if (!resta.isPositive()) {
            throw new AccesoDenegadoException("la concesión de la aplicación venció");
        }
        return ttl.compareTo(resta) < 0 ? ttl : resta;
    }

    /** Las operaciones salen de la política que envía el plano de control, no de una copia de la aplicación. */
    private AutorizarOperacion segun(Supplier<Autorizacion> actual) {
        return new AutorizarOperacion((empresa, rol) -> {
            Autorizacion x = actual.get();
            return x == null ? Set.of() : x.operaciones();
        }, auditoria);
    }

    /** Ejecuta {@code trabajo} en sesión+transacción con reintento (política por defecto). */
    public <T> T enTransaccion(String empresa, String rol, String usuarioFinal, Duration ttl, TrabajoTx<T> trabajo) {
        return enTransaccion(empresa, rol, usuarioFinal, ttl, trabajo, PoliticaReintento.POR_DEFECTO);
    }

    /**
     * Ejecuta {@code trabajo} dentro de una sesión y una <b>transacción JDBC</b>, con <b>reintento</b>
     * ante errores transitorios (deadlock, serialización, timeout, caída de conexión, recursos). Cada
     * intento es una sesión+transacción <b>fresca</b> con rollback limpio antes de reintentar (el pool
     * no se envenena). Fail-closed: agotados los intentos o ante un error permanente, lanza. El
     * {@code trabajo} puede ejecutarse varias veces: lo que haga <b>fuera</b> de la BD debe ser idempotente. Paridad con .NET.
     *
     * <p>Solo se reintenta lo que con seguridad <b>no se confirmó</b>. Si falla el {@code commit} y la BD no dijo
     * que lo rechazó, lanza {@link ResultadoInciertoException}. Un fallo posterior al {@code commit}, como el de
     * devolver la conexión, no oculta el resultado.
     */
    public <T> T enTransaccion(String empresa, String rol, String usuarioFinal, Duration ttl,
                               TrabajoTx<T> trabajo, PoliticaReintento politica) {
        return enTransaccion(empresa, Fuentes.PRINCIPAL, rol, usuarioFinal, ttl, trabajo, politica);
    }

    /** Como la anterior, en una fuente. La transacción abarca <b>solo esa base</b>. */
    public <T> T enTransaccion(String empresa, String fuente, String rol, String usuarioFinal, Duration ttl,
                               TrabajoTx<T> trabajo, PoliticaReintento politica) {
        exigirSinVerificador();
        return reintentar(() -> abrir(empresa, fuente, rol, usuarioFinal, () -> ttl), trabajo, politica);
    }

    /** Como {@link #enTransaccion}, para quien indique el token del IdP. */
    public <T> T enTransaccionConToken(String tokenIdp, String rol, Duration ttl, TrabajoTx<T> trabajo) {
        return enTransaccionConToken(tokenIdp, rol, ttl, trabajo, PoliticaReintento.POR_DEFECTO);
    }

    /** Como {@link #enTransaccion}, para quien indique el token del IdP. */
    public <T> T enTransaccionConToken(String tokenIdp, String rol, Duration ttl, TrabajoTx<T> trabajo,
                                       PoliticaReintento politica) {
        return enTransaccionConToken(tokenIdp, Fuentes.PRINCIPAL, rol, ttl, trabajo, politica);
    }

    /** Como la anterior, en una fuente. La transacción abarca <b>solo esa base</b>. */
    public <T> T enTransaccionConToken(String tokenIdp, String fuente, String rol, Duration ttl,
                                       TrabajoTx<T> trabajo, PoliticaReintento politica) {
        IdentidadVerificada quien = identificar(tokenIdp, fuente, rol);
        return reintentar(() -> abrir(quien, fuente, rol, ttl), trabajo, politica);
    }

    private static <T> T reintentar(Supplier<SesionGo> sesion, TrabajoTx<T> trabajo, PoliticaReintento politica) {
        PoliticaReintento pol = (politica != null) ? politica : PoliticaReintento.POR_DEFECTO;
        Throwable ultimo = null;
        for (int intento = 1; intento <= pol.maxIntentos(); intento++) {
            try {
                return intentar(sesion.get(), trabajo);
            } catch (ResultadoInciertoException e) {
                throw e; // quizá ya se aplicó: repetirla podría duplicarla
            } catch (Exception e) {
                if (!pol.esTransitorio(e)) {
                    // Error permanente: se propaga de inmediato (fail-closed).
                    if (e instanceof RuntimeException re) {
                        throw re;
                    }
                    throw new ClienteGoException("fallo en transacción (no transitorio)", e);
                }
                ultimo = e;
                if (intento >= pol.maxIntentos()) {
                    break; // agotado
                }
                try {
                    Thread.sleep(pol.retardo(intento).toMillis());
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new ClienteGoException("reintento interrumpido", ie);
                }
            }
        }
        throw new ReintentosAgotadosException(
                "transacción no completada tras " + pol.maxIntentos() + " intento(s)", pol.maxIntentos(), ultimo);
    }

    private static <T> T intentar(SesionGo s, TrabajoTx<T> trabajo) throws Exception {
        Exception fallo = null;
        try {
            Connection cx = s.conexion();
            boolean autoPrevio = cx.getAutoCommit();
            cx.setAutoCommit(false);
            T r;
            try {
                r = trabajo.ejecutar(s, cx);
                confirmar(cx);
            } catch (Exception e) {
                deshacer(cx, autoPrevio);
                throw e;
            }
            try {
                cx.setAutoCommit(autoPrevio);
            } catch (SQLException e) {
                LOG.log(System.Logger.Level.DEBUG, "la conexión falló tras confirmar; el pool la descarta", e);
            }
            return r;
        } catch (Exception e) {
            fallo = e;
            throw e;
        } finally {
            try {
                s.close();
            } catch (RuntimeException e) { // no cambia lo que pasó con la transacción
                if (fallo != null) {
                    fallo.addSuppressed(e);
                } else {
                    LOG.log(System.Logger.Level.WARNING, "la transacción se confirmó, pero falló el cierre de la sesión", e);
                }
            }
        }
    }

    private static void confirmar(Connection cx) throws SQLException {
        try {
            cx.commit();
        } catch (SQLException e) {
            if (PoliticaReintento.commitRechazado(e)) {
                throw e;
            }
            throw new ResultadoInciertoException(e);
        } catch (RuntimeException e) {
            throw new ResultadoInciertoException(e);
        }
    }

    /** Si no se puede deshacer, la conexión se corta: en JDBC, volver a autocommit confirmaría el trabajo a medias. */
    private static void deshacer(Connection cx, boolean autoPrevio) {
        try {
            cx.rollback();
            cx.setAutoCommit(autoPrevio);
        } catch (SQLException e) {
            try {
                cx.abort(Runnable::run);
            } catch (SQLException alCortar) {
                LOG.log(System.Logger.Level.DEBUG, "no se pudo cortar una conexión dañada", alCortar);
            }
        }
    }

    /** Resuelve la concesión vigente para un token opaco (vacío si expiró o fue revocada). */
    public Optional<Concesion> resolver(String tokenOpaco) {
        long inicio = System.nanoTime();
        try {
            Optional<Concesion> c = concesiones.resolver(tokenOpaco);
            anotar(c.map(Concesion::empresa).orElse(SIN_EMPRESA), c.map(Concesion::rolCalificado).orElse(null),
                    Operacion.RESOLVER_CONCESION, c.isPresent() ? Resultado.OK : Resultado.DENEGADO, inicio);
            return c;
        } catch (RuntimeException e) {
            anotar(SIN_EMPRESA, null, Operacion.RESOLVER_CONCESION, e, inicio);
            throw e;
        }
    }

    /** Kill switch por usuario (T1): la siguiente resolución ya ve el corte (GO-18). */
    public void revocarUsuario(String empresa, String usuarioFinal) {
        revocar(empresa, r -> r.revocarUsuario(empresa, usuarioFinal));
    }

    /** Kill switch por empresa (T1): corta a todos sus usuarios. */
    public void revocarEmpresa(String empresa) {
        revocar(empresa, r -> r.revocarEmpresa(empresa));
    }

    private void revocar(String empresa, Consumer<RevocarAcceso> corte) {
        RevocarAcceso r = requireRevocador();
        medir(empresa, null, Operacion.REVOCAR, () -> {
            corte.accept(r);
            return null;
        });
    }

    private RevocarAcceso requireRevocador() {
        if (revocador == null) {
            throw new IllegalStateException("revocador no configurado en el ClienteGo");
        }
        return revocador;
    }

    /** Punto de partida del cableado (composición raíz) del SDK. */
    public static Builder builder() {
        return new Builder();
    }

    /** Constructor fluido: {@code concesiones} y {@code fuente} son obligatorios; el resto, opcional. */
    public static final class Builder {
        private ProcesoConcesion concesiones;
        private FuenteDatosMultiTenant fuente;
        private ProcesoAuditoria auditoria;
        private AutorizarOperacion autorizador;
        private RevocarAcceso revocador;
        private VerificadorIdentidad verificador;
        private PublicadorTelemetria telemetria;
        private ClienteGobierno gobierno;
        private Duration vigilancia;

        /**
         * Exige que <b>esta aplicación</b> tenga una concesión aprobada para lo que abre, y toma de ahí la base y las
         * operaciones permitidas. Reemplaza a {@link #autorizador}. La autorización se renueva con la vigilancia de sesiones
         * (cada 5 s si no se indica otra cosa), que corta las que la pierden.
         */
        public Builder gobierno(ClienteGobierno gobierno) {
            this.gobierno = gobierno;
            return this;
        }

        /**
         * Revisa las sesiones abiertas cada {@code cada} y corta las vencidas y las revocadas. Es lo que tarda, como
         * mucho, en notarse una revocación en una sesión que la aplicación no cierra.
         */
        public Builder vigilarSesiones(Duration cada) {
            if (cada.toMillis() < 1) {
                throw new IllegalArgumentException("la vigilancia debe ser de al menos 1 ms");
            }
            this.vigilancia = cada;
            return this;
        }

        public Builder concesiones(ProcesoConcesion concesiones) {
            this.concesiones = concesiones;
            return this;
        }

        public Builder fuente(FuenteDatosMultiTenant fuente) {
            this.fuente = fuente;
            return this;
        }

        public Builder auditoria(ProcesoAuditoria auditoria) {
            this.auditoria = auditoria;
            return this;
        }

        public Builder autorizador(AutorizarOperacion autorizador) {
            this.autorizador = autorizador;
            return this;
        }

        public Builder revocador(RevocarAcceso revocador) {
            this.revocador = revocador;
            return this;
        }

        /** Exige el token del IdP para abrir sesión. */
        public Builder verificador(VerificadorIdentidad verificador) {
            this.verificador = verificador;
            return this;
        }

        /**
         * Publica cada apertura, resolución, revocación y rechazo, con su duración (ADR-019). Nunca lleva
         * secretos ni el usuario final; ese dato va en la auditoría.
         */
        public Builder telemetria(PublicadorTelemetria telemetria) {
            this.telemetria = telemetria;
            return this;
        }

        /**
         * Exige todo lo que protege una instalación real: identidad del IdP, gobierno de la aplicación, revocación, auditoría, y una
         * fuente de datos con TLS, rotación y cupo compartido con retención. Vigila las sesiones abiertas (cada 5 s si
         * no se indicó otra cosa).
         *
         * @throws IllegalStateException con <b>todo</b> lo que falta
         */
        public ClienteGo construirParaProduccion() {
            List<String> faltan = new ArrayList<>();
            if (verificador == null) {
                faltan.add("sin verificador, la aplicación dice quién es el usuario");
            }
            if (gobierno == null) {
                faltan.add("sin gobierno no se comprueba qué aplicación se conecta ni si tiene una concesión aprobada");
            }
            if (autorizador == null && gobierno == null) {
                faltan.add("sin autorizador no se controla qué puede hacer cada rol");
            }
            if (revocador == null) {
                faltan.add("sin revocador no se puede retirar un acceso");
            }
            if (auditoria == null) {
                faltan.add("sin auditoría no queda rastro de los accesos");
            } else {
                faltan.addAll(auditoria.problemasProduccion());
            }
            if (concesiones != null) {
                faltan.addAll(concesiones.problemasProduccion());
            }
            if (fuente != null) {
                faltan.addAll(fuente.exigirProduccion());
            }
            if (!faltan.isEmpty()) {
                throw new IllegalStateException("no apto para producción:\n- " + String.join("\n- ", faltan));
            }
            if (vigilancia == null) {
                vigilancia = Duration.ofSeconds(5);
            }
            return crear();
        }

        /** Para laboratorio y pruebas: no comprueba nada. En una instalación real, {@link #construirParaProduccion}. */
        public ClienteGo construir() {
            LOG.log(System.Logger.Level.WARNING, "ClienteGo en modo laboratorio: no se comprueban las protecciones");
            return crear();
        }

        private ClienteGo crear() {
            if (concesiones == null) {
                throw new IllegalStateException("ClienteGo requiere 'concesiones' (ProcesoConcesion)");
            }
            if (fuente == null) {
                throw new IllegalStateException("ClienteGo requiere 'fuente' (FuenteDatosMultiTenant)");
            }
            if (gobierno != null) {
                if (autorizador != null) {
                    throw new IllegalStateException("con 'gobierno' la política la da el plano de control: quita 'autorizador'");
                }
                if (vigilancia == null) {
                    vigilancia = Duration.ofSeconds(5);
                }
            }
            return new ClienteGo(this);
        }
    }
}
