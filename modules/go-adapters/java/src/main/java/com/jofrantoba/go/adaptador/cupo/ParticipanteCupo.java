package com.jofrantoba.go.adaptador.cupo;

import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.dto.Fuentes;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Un pool frente al cupo de su base y, si se configuró, al de su servidor: lleva la cuenta de sus permisos y los
 * mantiene vigentes. El mismo permiso ocupa un lugar en cada uno. Uso interno.
 */
public final class ParticipanteCupo {

    /** Cada cuánto debe llamarse a {@link #pulso()}. */
    public static final Duration PULSO = Duration.ofMillis(250);

    private static final System.Logger LOG = System.getLogger(ParticipanteCupo.class.getName());
    private static final long SONDEO_MS = 50;
    /** Tiempo mínimo de servicio antes de ceder la última conexión, para no abrir y cerrar sin parar. */
    private static final long TURNO_NANOS = Duration.ofSeconds(1).toNanos();

    private static final class Ambito {
        final ControlCupos control;
        final String nombre;
        volatile boolean otroEspera;

        Ambito(ControlCupos control, String nombre) {
            this.control = control;
            this.nombre = nombre;
        }
    }

    private final List<Ambito> ambitos; // la base y, si hay límite, el servidor
    private final Descriptor descriptor;
    private final String id = UUID.randomUUID().toString();
    private final Map<String, Long> permisos = new ConcurrentHashMap<>(); // permiso → desde cuándo
    private final Map<String, Boolean> porSoltar = new ConcurrentHashMap<>(); // no se pudo avisar → ¿es dudosa?
    private final long cadaRenovacion;
    private long renovado = System.nanoTime();
    private volatile boolean negado;
    private volatile Ambito lleno;

    public ParticipanteCupo(OpcionesCupo opciones, Descriptor d) {
        Ambito base = new Ambito(opciones.control(), Fuentes.ambitoCupo(d.empresa(), d.fuente()));
        this.ambitos = opciones.servidor() == null ? List.of(base)
                : List.of(base, new Ambito(opciones.servidor(), Fuentes.ambitoServidor(d.motor(), d.host(), d.puerto())));
        this.descriptor = d;
        this.lleno = base;
        this.cadaRenovacion = ambitos.stream().mapToLong(a -> a.control.vigencia().toNanos() / 3).min().orElseThrow();
    }

    /** Toma un permiso; insiste mientras {@code haceFalta}. */
    public String tomar(BooleanSupplier haceFalta) {
        String permiso = UUID.randomUUID().toString();
        while (!adquirir(permiso)) {
            negado = true;
            try {
                Thread.sleep(SONDEO_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw agotado(e);
            }
            if (!haceFalta.getAsBoolean()) {
                throw agotado(null);
            }
        }
        negado = false;
        permisos.put(permiso, System.nanoTime());
        return permiso;
    }

    /** Un lugar en cada ámbito, o en ninguno. */
    private boolean adquirir(String permiso) {
        int tomados = 0;
        try {
            for (Ambito a : ambitos) {
                if (!a.control.adquirir(a.nombre, id, permiso)) {
                    lleno = a;
                    return false;
                }
                tomados++;
            }
            return true;
        } finally {
            if (tomados < ambitos.size()) {
                for (Ambito a : ambitos.subList(0, tomados)) {
                    try {
                        a.control.descartar(a.nombre, id, permiso);
                    } catch (RuntimeException e) {
                        LOG.log(System.Logger.Level.WARNING, "no se pudo descartar un permiso de cupo; vencerá solo", e);
                    }
                }
            }
        }
    }

    /** El cupo lleno que impidió abrir la última vez. */
    public CupoAgotadoException agotado(Throwable causa) {
        return new CupoAgotadoException(lleno.nombre, causa);
    }

    /** Va a abrir con este usuario de BD. Si no se puede anotar, falla y no se debe abrir. */
    public void abriendo(String permiso, String usuario) {
        SesionBd sesion = SesionBd.de(usuario, descriptor);
        for (Ambito a : ambitos) {
            a.control.abriendo(a.nombre, id, permiso, sesion);
        }
    }

    /**
     * La conexión ya abrió: su turno cuenta desde aquí, para que una apertura lenta no lo consuma. Falla si el lugar
     * se perdió mientras se abría, o si no se puede saber: hay que cerrarla.
     */
    public void abierta(String permiso) {
        permisos.replace(permiso, System.nanoTime());
        for (Ambito a : ambitos) {
            if (!a.control.abierta(a.nombre, id, permiso)) {
                throw new IllegalStateException("el lugar en el cupo se perdió mientras se abría la conexión");
            }
        }
    }

    /** ¿Importa comprobar que las conexiones se cerraron? */
    public boolean retiene() {
        return ambitos.stream().anyMatch(a -> a.control.retiene());
    }

    /** El último intento de abrir una conexión chocó con el cupo. */
    public boolean negado() {
        return negado;
    }

    /** Otro participante espera un lugar (según el último pulso). */
    public boolean otroEspera() {
        return ambitos.stream().anyMatch(a -> a.otroEspera);
    }

    /** ¿Debe cerrarse esta conexión para dar lugar a otro? Ante un fallo de Valkey, no. */
    public boolean debeCeder(String permiso, boolean ociosa) {
        Long desde = permisos.get(permiso);
        if (!otroEspera() || desde == null) {
            return false;
        }
        synchronized (this) { // sin un pulso en medio que lo vuelva a anotar
            boolean turnoCumplido = System.nanoTime() - desde >= TURNO_NANOS;
            for (Ambito a : ambitos) {
                try {
                    if (a.otroEspera && a.control.ceder(a.nombre, id, permiso, ociosa, turnoCumplido)) {
                        permisos.remove(permiso);
                        return true;
                    }
                } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.WARNING, "no se pudo consultar si ceder una conexión", e);
                }
            }
            return false;
        }
    }

    /** La conexión física ya se cerró. Si no se puede avisar, se reintenta en cada pulso. */
    public void soltar(String permiso) {
        devolver(permiso, false);
    }

    /** No se sabe si la conexión física sigue abierta: su lugar no se libera sin comprobarlo. */
    public void dudar(String permiso) {
        devolver(permiso, true);
    }

    private synchronized void devolver(String permiso, boolean dudosa) {
        permisos.remove(permiso);
        if (!avisar(permiso, dudosa)) {
            porSoltar.put(permiso, dudosa);
        }
    }

    private boolean avisar(String permiso, boolean dudosa) {
        try {
            for (Ambito a : ambitos) {
                if (dudosa) {
                    a.control.dudoso(a.nombre, id, permiso);
                } else {
                    a.control.liberar(a.nombre, id, permiso);
                }
            }
            return true;
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "no se pudo devolver un permiso de cupo; se reintentará", e);
            return false;
        }
    }

    /** Renueva los permisos cuando toca y averigua si alguien espera. */
    public synchronized void pulso() {
        for (var p : porSoltar.entrySet()) {
            if (!avisar(p.getKey(), p.getValue())) {
                break; // Valkey sigue sin responder
            }
            porSoltar.remove(p.getKey());
        }
        if (permisos.isEmpty()) {
            ambitos.forEach(a -> a.otroEspera = false);
            return;
        }
        long ahora = System.nanoTime();
        boolean toca = ahora - renovado >= cadaRenovacion;
        List<String> renovar = toca ? List.copyOf(permisos.keySet()) : List.of();
        boolean todos = true;
        for (Ambito a : ambitos) {
            try {
                a.otroEspera = a.control.renovar(a.nombre, id, renovar);
            } catch (RuntimeException e) {
                a.otroEspera = false;
                todos = false;
                LOG.log(System.Logger.Level.WARNING, "no se pudieron renovar los permisos de cupo", e);
            }
        }
        if (toca && todos) {
            renovado = ahora;
        }
    }
}
