package com.jofrantoba.go.cp.proceso;

import com.jofrantoba.go.contracts.dto.CredencialEnUso;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.dto.Fuentes;
import com.jofrantoba.go.contracts.puerto.RegistroGeneracion;
import com.jofrantoba.go.contracts.puerto.RepositorioDescriptor;
import com.jofrantoba.go.contracts.puerto.RevocadorCredencial;
import com.jofrantoba.go.contracts.puerto.TerminadorSesiones;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Caso de uso <b>RotarCredenciales</b> (Process). Es la única operación de rotación: la usan
 * igual la manual y la programada ({@link ProgramadorRotacion}).
 *
 * <ol>
 *   <li>avanza la generación; desde ahí nadie puede abrir conexiones de la anterior;</li>
 *   <li>espera a que las réplicas drenen sus pools anteriores, hasta el límite elegido;</li>
 *   <li>corta en la BD lo que quede, revoca su lease y lo retira del registro;</li>
 *   <li>comprueba en la BD que no quedan sesiones de los usuarios anteriores.</li>
 * </ol>
 *
 * <p>{@link #rotarSinForzar} se detiene en el paso 1: las transacciones en curso terminan a su
 * ritmo. {@link #estado} dice qué falta y {@link #forzarCierre} corta lo pendiente cuando se decida.
 */
public final class RotarCredenciales {

    /** Lo que se espera, tras ordenar el cierre, a que las réplicas cierren sesiones de usuarios compartidos. */
    private static final Duration GRACIA_ESTATICAS = Duration.ofSeconds(5);

    private final RegistroGeneracion registro;
    private final RepositorioDescriptor descriptores;
    private final RevocadorCredencial revocador;
    private final TerminadorSesiones terminador;
    private final ProcesoAuditoria auditoria; // puede ser null: sin auditoría
    private final Duration limiteDrenaje;
    private final String fuente;

    /**
     * @param limiteDrenaje límite por defecto de {@link #rotar(String, String)} (y de la rotación
     *                      programada) antes de forzar el cierre; {@code null} = no forzar nunca
     */
    public RotarCredenciales(RegistroGeneracion registro, RepositorioDescriptor descriptores,
                             RevocadorCredencial revocador, TerminadorSesiones terminador,
                             ProcesoAuditoria auditoria, Duration limiteDrenaje) {
        this(registro, descriptores, revocador, terminador, auditoria, limiteDrenaje, Fuentes.PRINCIPAL);
    }

    private RotarCredenciales(RegistroGeneracion registro, RepositorioDescriptor descriptores,
                              RevocadorCredencial revocador, TerminadorSesiones terminador,
                              ProcesoAuditoria auditoria, Duration limiteDrenaje, String fuente) {
        this.fuente = Fuentes.validar(fuente);
        this.registro = registro;
        this.descriptores = descriptores;
        this.revocador = revocador;
        this.terminador = terminador;
        this.auditoria = auditoria;
        this.limiteDrenaje = limiteDrenaje;
    }

    /** Las mismas operaciones, sobre otra fuente de la empresa. Rotar una no afecta a las demás. */
    public RotarCredenciales enFuente(String fuente) {
        return new RotarCredenciales(registro, descriptores, revocador, terminador, auditoria, limiteDrenaje, fuente);
    }

    /** El rol con el que el registro y la auditoría conocen el pool. */
    String clave(String rol) {
        return Fuentes.rolCalificado(fuente, rol);
    }

    /** Rotación con la política por defecto: con límite, o sin forzar si se configuró {@code null}. */
    public ResultadoRotacion rotar(String empresa, String rol) {
        return limiteDrenaje == null ? rotarSinForzar(empresa, rol) : rotar(empresa, rol, limiteDrenaje);
    }

    /** Las transacciones en curso tienen hasta {@code limite} para terminar; después se cortan. */
    public ResultadoRotacion rotar(String empresa, String rol, Duration limite) {
        return ejecutar(empresa, rol, limite, "ROTAR_CREDENCIALES");
    }

    /**
     * Pasa a credenciales nuevas y vuelve de inmediato, sin cortar nada: cada conexión anterior se
     * cierra cuando la aplicación la devuelve. Si queda alguna, el acta está {@code enDrenaje()}.
     */
    public ResultadoRotacion rotarSinForzar(String empresa, String rol) {
        Descriptor d = descriptor(empresa, rol);
        long generacion = registro.avanzar(empresa, clave(rol));
        return auditar(empresa, rol, "ROTAR_CREDENCIALES_SIN_FORZAR", foto(d, empresa, rol, generacion));
    }

    /** Qué queda de generaciones anteriores, sin cortar ni cambiar nada. */
    public ResultadoRotacion estado(String empresa, String rol) {
        return foto(descriptor(empresa, rol), empresa, rol, registro.actual(empresa, clave(rol)));
    }

    /** Corta ya lo que siga pendiente de rotaciones anteriores. No abre otra generación. */
    public ResultadoRotacion forzarCierre(String empresa, String rol) {
        Descriptor d = descriptor(empresa, rol);
        return cerrar(d, empresa, rol, registro.actual(empresa, clave(rol)), Duration.ZERO, "FORZAR_CIERRE_CREDENCIALES");
    }

    /** Clave comprometida: corta de inmediato las sesiones anteriores, aunque haya transacciones. */
    public ResultadoRotacion rotarEmergencia(String empresa, String rol) {
        return ejecutar(empresa, rol, Duration.ZERO, "ROTAR_CREDENCIALES_EMERGENCIA");
    }

    private ResultadoRotacion ejecutar(String empresa, String rol, Duration espera, String accion) {
        Descriptor d = descriptor(empresa, rol);
        return cerrar(d, empresa, rol, registro.avanzar(empresa, clave(rol)), espera, accion);
    }

    private Descriptor descriptor(String empresa, String rol) {
        return descriptores.buscar(empresa, fuente, rol)
                .orElseThrow(() -> new DescriptorNoEncontradoException(empresa, clave(rol)));
    }

    private ResultadoRotacion foto(Descriptor d, String empresa, String rol, long generacion) {
        List<CredencialEnUso> previas = registro.anteriores(empresa, clave(rol), generacion);
        List<String> errores = new ArrayList<>();
        int restantes = restantes(d, empresa, rol, generacion, previas, errores);
        return new ResultadoRotacion(generacion, previas.size(), 0, 0, restantes, List.copyOf(errores));
    }

    private ResultadoRotacion auditar(String empresa, String rol, String accion, ResultadoRotacion r) {
        if (auditoria != null) {
            auditoria.registrar(empresa, "*", accion,
                    clave(rol) + (r.completa() ? ":COMPLETA" : r.enDrenaje() ? ":EN_DRENAJE" : ":INCOMPLETA"));
        }
        return r;
    }

    private ResultadoRotacion cerrar(Descriptor d, String empresa, String rol, long generacion, Duration espera,
                                     String accion) {
        List<CredencialEnUso> previas = registro.anteriores(empresa, clave(rol), generacion);

        List<CredencialEnUso> quedan = esperarDrenaje(empresa, rol, generacion, espera);
        List<String> errores = new ArrayList<>();
        int forzadas = 0;
        for (CredencialEnUso uso : quedan) {
            if (!uso.estatica() && cortar(d, uso, errores)) {
                forzadas++;
            }
        }
        if (!quedan.isEmpty()) {
            registro.exigirCierre(empresa, clave(rol), generacion); // las réplicas sueltan también su extremo
            forzadas += esperarEstaticas(empresa, rol, generacion, quedan, errores);
        }
        int huerfanas = 0;
        try {
            huerfanas = terminador.terminarHuerfanas(d);
        } catch (RuntimeException e) {
            errores.add("sesiones huérfanas: " + e.getMessage());
        }
        int restantes = restantes(d, empresa, rol, generacion, previas, errores);
        return auditar(empresa, rol, accion, new ResultadoRotacion(
                generacion, previas.size(), forzadas, huerfanas, restantes, List.copyOf(errores)));
    }

    /**
     * Un usuario estático lo comparte la generación nueva: no se corta en la BD, lo cierra la propia
     * réplica al recibir la orden. Devuelve cuántas cerró.
     */
    private int esperarEstaticas(String empresa, String rol, long generacion, List<CredencialEnUso> quedan,
                                 List<String> errores) {
        long estaticas = quedan.stream().filter(CredencialEnUso::estatica).count();
        long fin = System.nanoTime() + GRACIA_ESTATICAS.toNanos();
        long vivas = estaticas;
        while (vivas > 0 && System.nanoTime() < fin) {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            vivas = registro.anteriores(empresa, clave(rol), generacion).stream().filter(CredencialEnUso::estatica).count();
        }
        if (vivas > 0) {
            errores.add(vivas + " conexión(es) con credencial estática sin cerrar: su réplica no respondió");
        }
        return (int) Math.max(0, estaticas - vivas);
    }

    private List<CredencialEnUso> esperarDrenaje(String empresa, String rol, long generacion, Duration espera) {
        long fin = System.nanoTime() + espera.toNanos();
        List<CredencialEnUso> quedan = registro.anteriores(empresa, clave(rol), generacion);
        while (!quedan.isEmpty() && System.nanoTime() < fin) {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return quedan; // se corta ya lo pendiente: no dejar la rotación a medias
            }
            quedan = registro.anteriores(empresa, clave(rol), generacion);
        }
        return quedan;
    }

    /** Corta primero la sesión y después revoca: borrar el usuario antes la dejaría sin dueño. */
    private boolean cortar(Descriptor d, CredencialEnUso uso, List<String> errores) {
        if (enOtraBase(d, uso)) {
            errores.add("usuario " + uso.usuario() + ": se abrió en " + uso.destino() + " y el pool ahora apunta a "
                    + d.destino() + "; sigue anotado hasta que su réplica lo cierre");
            return false;
        }
        try {
            int vivas = terminador.terminar(d, uso.usuario());
            revocador.revocar(uso.leaseId());
            if (vivas > 0) {
                errores.add("usuario " + uso.usuario() + ": " + vivas + " sesión(es) sin cortar");
                return false; // se conserva en el registro: la próxima rotación lo reintenta
            }
            registro.retirar(uso);
            return true;
        } catch (RuntimeException e) {
            errores.add("usuario " + uso.usuario() + ": " + e.getMessage());
            return false;
        }
    }

    /**
     * La base del pool cambió después de abrir la conexión. Buscarla en la nueva daría cero y se perdería su rastro; a
     * la anterior no se entra como administrador solo porque lo diga el registro.
     */
    private static boolean enOtraBase(Descriptor d, CredencialEnUso uso) {
        return !uso.destino().isEmpty() && !uso.destino().equals(d.destino());
    }

    /** Conexiones anteriores vivas: las que ve la BD y las que siguen anotadas, sin contarlas dos veces. */
    private int restantes(Descriptor d, String empresa, String rol, long generacion,
                          List<CredencialEnUso> previas, List<String> errores) {
        List<CredencialEnUso> anotadas = registro.anteriores(empresa, clave(rol), generacion);
        int vivas = 0;
        for (CredencialEnUso uso : previas) {
            int anotada = anotadas.contains(uso) ? 1 : 0;
            if (uso.estatica() || enOtraBase(d, uso)) {
                vivas += anotada; // la generación nueva usa el mismo usuario: contarlo en la BD no dice nada
                continue;
            }
            try {
                vivas += Math.max(anotada, terminador.contar(d, uso.usuario()));
            } catch (RuntimeException e) {
                errores.add("comprobación de " + uso.usuario() + ": " + e.getMessage());
            }
        }
        return vivas;
    }
}
