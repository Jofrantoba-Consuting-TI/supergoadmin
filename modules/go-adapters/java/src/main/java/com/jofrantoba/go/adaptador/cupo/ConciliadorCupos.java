package com.jofrantoba.go.adaptador.cupo;

import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.dto.Fuentes;
import com.jofrantoba.go.contracts.puerto.RepositorioDescriptor;
import com.jofrantoba.go.contracts.puerto.TerminadorSesiones;

import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Decide qué pasa con los lugares de las réplicas que dejaron de responder
 * ({@link ControlCuposValkey#reteniendoInciertos}): cuenta en la BD las sesiones de su usuario y libera solo los que
 * <b>comprueba cerrados</b>. Ante cualquier duda, el lugar sigue ocupado.
 *
 * <p>Va en el plano de control, no en las aplicaciones: necesita la conexión administrativa del
 * {@link TerminadorSesiones}. Se pone en marcha con {@link #programar}; varias instancias no se estorban.
 *
 * <p>Al devolver los lugares de un participante que <b>dejó de renovar</b> (se le venció un permiso y no volvió a
 * llamar), no tiene permisos vigentes ni espera lugar, lo <b>releva</b> en el mismo paso atómico
 * ({@link ControlCupos#fencer}, P0-02): si ese zombi reaparece, no toma, no renueva ni abre, y sus permisos viejos no
 * resucitan. A un participante vivo no se le releva: el que renueva no consta como vencido, y el que quedó ocioso tras
 * una conexión dudosa tampoco, porque nunca se le venció nada. Una instancia nueva del mismo participante, con una
 * generación posterior, sigue operando.
 *
 * <p>Con un usuario por conexión (credenciales de OpenBao) la comprobación es exacta. Con un usuario compartido se
 * liberan los que sobran: nunca quedan menos lugares ocupados que sesiones. Si ese usuario también se usa fuera de GO,
 * o en otra base del mismo servidor, esas sesiones retienen lugares de más.
 */
public final class ConciliadorCupos {

    private static final System.Logger LOG = System.getLogger(ConciliadorCupos.class.getName());

    /** @param retenidos lugares que siguen ocupados sin saber si su sesión se cerró */
    public record Resultado(int liberados, int retenidos) {
    }

    private record Grupo(String usuario, String destino) {
        static Grupo de(ControlCuposValkey.Anotada a) {
            return new Grupo(a.sesion().usuario(), a.sesion().destino());
        }
    }

    private final ControlCuposValkey control;
    private final RepositorioDescriptor descriptores;
    private final TerminadorSesiones sesiones;
    private Set<String> abriendoAntes = new HashSet<>();

    /** @param descriptores de dónde salen los servidores: lo anotado en Valkey no basta para conectarse como administrador */
    public ConciliadorCupos(ControlCuposValkey control, RepositorioDescriptor descriptores, TerminadorSesiones sesiones) {
        this.control = control;
        this.descriptores = descriptores;
        this.sesiones = sesiones;
    }

    /** Concilia cada {@code cada} hasta que se cierre lo devuelto. */
    public AutoCloseable programar(Duration cada) {
        var reloj = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("go-conciliador").factory());
        reloj.scheduleWithFixedDelay(() -> {
            try {
                conciliar();
            } catch (RuntimeException e) { // si escapa, no habría más pasadas
                LOG.log(System.Logger.Level.WARNING, "no se pudieron conciliar los cupos; se reintentará", e);
            }
        }, 0, cada.toMillis(), TimeUnit.MILLISECONDS);
        return reloj::shutdownNow;
    }

    /** Una pasada por todas las bases y servidores con lugares inciertos. */
    public synchronized Resultado conciliar() {
        int liberados = 0;
        int retenidos = 0;
        Set<String> abriendo = new HashSet<>();
        for (String ambito : control.ambitos()) {
            Map<Grupo, List<ControlCuposValkey.Anotada>> inciertas = control.anotadas(ambito).stream()
                    .filter(ControlCuposValkey.Anotada::incierta).collect(Collectors.groupingBy(Grupo::de));
            for (var g : inciertas.entrySet()) {
                int libres = 0;
                try {
                    libres = conciliar(ambito, g.getKey(), g.getValue(), abriendo);
                } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.WARNING, "no se pudo comprobar si se cerraron unas sesiones; siguen contando", e);
                }
                liberados += libres;
                retenidos += g.getValue().size() - libres;
            }
        }
        abriendoAntes = abriendo;
        return new Resultado(liberados, retenidos);
    }

    private int conciliar(String ambito, Grupo grupo, List<ControlCuposValkey.Anotada> inciertas, Set<String> abriendo) {
        SesionBd una = inciertas.get(0).sesion();
        Descriptor d = descriptores.buscar(una.empresa(), una.fuente(), una.rol()).orElse(null);
        if (d == null || !d.destino().equals(una.destino())) {
            LOG.log(System.Logger.Level.WARNING, "la base de {0}/{1} ya no está definida igual: hay {2} lugares sin comprobar",
                    una.empresa(), una.fuente(), inciertas.size());
            return 0;
        }
        Set<String> vigentesAntes = vigentes(control.anotadas(ambito), grupo);
        int enLaBd = sesiones.contarPosibles(d, una.usuario());
        List<ControlCuposValkey.Anotada> despues = control.anotadas(ambito);
        // Abiertas durante todo el conteo: esas sesiones ya tienen quien responda por ellas.
        long conDueno = vigentes(despues, grupo).stream().filter(vigentesAntes::contains).count();
        Map<String, ControlCuposValkey.Anotada> siguen = despues.stream()
                .filter(a -> a.incierta() && Grupo.de(a).equals(grupo))
                .collect(Collectors.toMap(ControlCuposValkey.Anotada::permiso, Function.identity()));
        long sobran = conDueno + siguen.size() - enLaBd;
        List<String> libres = inciertas.stream().map(ControlCuposValkey.Anotada::permiso).filter(siguen::containsKey)
                .filter(p -> siguen.get(p).sesion().abierta() || !primeraVez(ambito + '|' + p, abriendo))
                .sorted().limit(Math.max(0, sobran)).toList(); // en orden: dos conciliadores eligen los mismos
        return libres.isEmpty() ? 0 : control.liberarInciertos(ambito, deQuien(libres, siguen)).cuantos();
    }

    /** Si se detuvo justo al abrir, la sesión podría aparecer un instante después: se espera a otra pasada. */
    private boolean primeraVez(String permiso, Set<String> abriendo) {
        abriendo.add(permiso);
        return !abriendoAntes.contains(permiso);
    }

    /** Cada permiso con el participante que lo anotó, en el mismo orden. */
    private static Map<String, String> deQuien(List<String> permisos, Map<String, ControlCuposValkey.Anotada> anotadas) {
        Map<String, String> r = new LinkedHashMap<>();
        permisos.forEach(p -> r.put(p, anotadas.get(p).participante()));
        return r;
    }

    private static Set<String> vigentes(List<ControlCuposValkey.Anotada> todas, Grupo grupo) {
        return todas.stream().filter(a -> a.vigente() && a.sesion().abierta() && Grupo.de(a).equals(grupo))
                .map(ControlCuposValkey.Anotada::permiso).collect(Collectors.toSet());
    }

    /**
     * Libera <b>sin comprobar</b> los lugares inciertos de una base y los suyos en el servidor. Para un operador que ya
     * verificó el cierre por su cuenta, por ejemplo si la base se dio de baja o cambió de servidor. Queda en el log.
     *
     * @param operador quién lo decide
     * @param motivo   cómo comprobó que ya no hay sesiones
     * @return lugares liberados en la base
     */
    public int liberarSinComprobar(String empresa, String fuente, String operador, String motivo) {
        if (operador == null || operador.isBlank() || motivo == null || motivo.isBlank()) {
            throw new IllegalArgumentException("liberar sin comprobar exige quién lo decide y por qué");
        }
        String base = Fuentes.ambitoCupo(empresa, fuente);
        int liberados = 0;
        for (String ambito : control.ambitos()) {
            Map<String, String> suyos = new LinkedHashMap<>();
            control.anotadas(ambito).stream()
                    .filter(a -> a.incierta() && a.sesion().empresa().equals(empresa) && a.sesion().fuente().equals(fuente))
                    .forEach(a -> suyos.put(a.permiso(), a.participante()));
            int n = suyos.isEmpty() ? 0 : control.liberarInciertos(ambito, suyos).cuantos();
            liberados += ambito.equals(base) ? n : 0;
        }
        LOG.log(System.Logger.Level.WARNING, "{0} liberó sin comprobar {1} lugares de {2}/{3}: {4}",
                operador, liberados, empresa, fuente, motivo);
        return liberados;
    }
}
