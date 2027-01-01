package com.jofrantoba.go.sdk;

import com.jofrantoba.go.contracts.dto.Autorizacion;
import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.cp.proceso.AccesoDenegadoException;
import com.jofrantoba.go.cp.proceso.AutorizarOperacion;
import com.jofrantoba.go.cp.proceso.ProcesoAuditoria;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Sesión de acceso abierta por {@link ClienteGo}: envuelve la conexión ya resuelta (con identidad
 * propagada) y el token opaco. Al cerrarse <b>devuelve</b> la conexión (al pool) y audita el cierre.
 * La app opera sobre {@link #conexion()} sin ver secretos. {@code AutoCloseable} → try-with-resources.
 */
public final class SesionGo implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(SesionGo.class.getName());

    private final String token;
    private final Concesion concesion;
    private final Connection conexion;
    private final AutorizarOperacion autorizador; // nullable
    private final ProcesoAuditoria auditoria;     // nullable
    private final Consumer<SesionGo> alCerrar;
    private final Autorizacion alAbrir;           // nullable: sin gobierno
    private final Supplier<Autorizacion> actual;  // nullable: sin gobierno
    private boolean cerrada;
    private volatile boolean cortada;
    private volatile boolean corteConfirmado;

    SesionGo(String token, Concesion concesion, Connection conexion,
             AutorizarOperacion autorizador, ProcesoAuditoria auditoria, Consumer<SesionGo> alCerrar,
             Autorizacion alAbrir, Supplier<Autorizacion> actual) {
        this.alAbrir = alAbrir;
        this.actual = actual;
        this.alCerrar = alCerrar;
        this.token = token;
        this.concesion = concesion;
        this.conexion = conexion;
        this.autorizador = autorizador;
        this.auditoria = auditoria;
    }

    /** Conexión de BD con la identidad del usuario final ya aplicada. */
    public Connection conexion() {
        return conexion;
    }

    /** Token opaco de la concesión (no es la llave; no viaja en claro). */
    public String token() {
        return token;
    }

    /** Concesión resuelta (sin secretos). */
    public Concesion concesion() {
        return concesion;
    }

    /** Default-deny (T3): ¿la política permite esta operación para la concesión? */
    public boolean permite(String operacion) {
        exigirAutorizador();
        return vigente() && autorizador.permite(concesion, operacion);
    }

    /** Default-deny (T3): exige la operación o falla (auditando la negación). */
    public void exigir(String operacion) {
        exigirAutorizador();
        if (!vigente()) {
            throw new AccesoDenegadoException("la sesión venció o fue revocada");
        }
        autorizador.exigir(concesion, operacion);
    }

    private boolean vigente() {
        return !cortada && concesion.expiraEn().isAfter(Instant.now());
    }

    /**
     * Lo que respaldó la apertura sigue en pie: misma concesión, misma base y ninguna operación retirada. Recortar la
     * política corta la sesión, porque pudo decidir qué hacer con la anterior; ampliarla no.
     */
    boolean autorizada() {
        if (actual == null) {
            return true;
        }
        Autorizacion a = actual.get();
        return a != null && a.concesion().equals(alAbrir.concesion()) && a.fuente().equals(alAbrir.fuente())
                && a.operaciones().containsAll(alAbrir.operaciones());
    }

    /**
     * Le quita la conexión a la aplicación aunque la esté usando: su próxima operación falla. El corte niega nuevos
     * usos de inmediato, pero la sesión <b>no sale de la vigilancia</b> hasta que el cierre físico de la conexión se
     * confirma: si {@code abort} falla (red caída, etc.) se reintenta en el siguiente pulso. Es idempotente: una vez
     * confirmado el corte, no vuelve a abortar ni a auditar.
     */
    void cortar(String motivo) {
        cortada = true; // niega nuevos usos ya mismo (CUT_PENDING), aunque el cierre físico aún no se logre
        if (corteConfirmado) {
            return; // ya se cerró físicamente: no repetir abort ni auditoría
        }
        try {
            conexion.abort(Runnable::run);
        } catch (SQLException e) {
            // Sigue en el set 'abiertas': el próximo ciclo de vigilancia reintentará el corte.
            LOG.log(System.Logger.Level.WARNING, "no se pudo cortar una sesión (se reintentará): " + motivo, e);
            return;
        }
        corteConfirmado = true;
        alCerrar.accept(this); // recién con el cierre físico confirmado la sesión deja de vigilarse
        auditar("SESION_CORTADA:" + motivo, concesion.rolCalificado());
    }

    /** Registra un evento de auditoría atribuido al usuario final (cadena HMAC). */
    public void auditar(String accion, String recurso) {
        if (auditoria != null) {
            auditoria.registrar(concesion.empresa(), concesion.usuarioFinal(), accion, recurso);
        }
    }

    private void exigirAutorizador() {
        if (autorizador == null) {
            throw new IllegalStateException("autorizador no configurado en el ClienteGo");
        }
    }

    @Override
    public void close() {
        if (cerrada) {
            return;
        }
        cerrada = true;
        alCerrar.accept(this);
        try {
            conexion.close(); // devuelve la conexión al pool (no la cierra físicamente)
        } catch (SQLException e) {
            throw new ClienteGoException("fallo al cerrar la sesión", e);
        }
        if (auditoria != null) {
            auditoria.registrar(concesion.empresa(), concesion.usuarioFinal(), "CERRAR_SESION", concesion.rolCalificado());
        }
    }
}
