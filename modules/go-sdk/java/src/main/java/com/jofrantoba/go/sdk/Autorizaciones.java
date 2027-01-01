package com.jofrantoba.go.sdk;

import com.jofrantoba.go.contracts.dto.AmbitoAcceso;
import com.jofrantoba.go.contracts.dto.Autorizacion;
import com.jofrantoba.go.contracts.puerto.ClienteGobierno;
import com.jofrantoba.go.cp.proceso.AccesoDenegadoException;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lo que el plano de control autorizó a esta aplicación, mientras siga vigente. Se renueva en segundo plano: abrir una
 * sesión casi nunca espera a la red, y si el plano de control no responde nada se extiende.
 */
final class Autorizaciones {

    private static final System.Logger LOG = System.getLogger(Autorizaciones.class.getName());

    /** Lo que nadie usa deja de renovarse. */
    private static final long OLVIDO = Duration.ofMinutes(10).toNanos();

    /**
     * Lo que el plano de control decidió para un ámbito. {@code autorizacion == null} es una <b>lápida de
     * denegación</b>: deniega y, a la vez, impide que una respuesta {@code allow} más vieja (menor {@link #gen})
     * reponga el acceso. {@code gen} ordena las respuestas por el momento en que se <i>pidieron</i>, no en que llegaron.
     */
    private record Estado(Autorizacion autorizacion, long vence, long gen) {
    }

    private final ClienteGobierno gobierno;
    private final Map<AmbitoAcceso, Estado> estados = new ConcurrentHashMap<>();
    private final Map<AmbitoAcceso, Long> usos = new ConcurrentHashMap<>();
    /** Reloj monótono de consultas: cada llamada al plano de control toma su número antes de salir a la red. */
    private final AtomicLong reloj = new AtomicLong();

    Autorizaciones(ClienteGobierno gobierno) {
        this.gobierno = gobierno;
    }

    /** @throws AccesoDenegadoException si el plano de control dice que no */
    Autorizacion exigir(AmbitoAcceso a) {
        Autorizacion v = vigente(a);
        if (v == null) {
            // Devuelve lo que el plano de control respondió a ESTA consulta, no lo que quedó en el caché: otra
            // consulta concurrente más nueva pudo dejar una lápida, pero quien preguntó antes de esa decisión
            // recibe la respuesta que le correspondía; la vigilancia de sesiones hará cumplir el corte posterior.
            v = consultar(List.of(a)).get(0).orElse(null);
        }
        if (v == null) {
            throw new AccesoDenegadoException("la aplicación no tiene una concesión vigente para "
                    + a.empresa() + "/" + a.servicio() + "/" + a.perfil());
        }
        return v;
    }

    /** {@code null} = denegada (o con lápida), o vencida sin poder renovarla. */
    Autorizacion vigente(AmbitoAcceso a) {
        usos.put(a, System.nanoTime());
        Estado e = estados.get(a);
        return e != null && e.autorizacion != null && e.vence - System.nanoTime() > 0 ? e.autorizacion : null;
    }

    void renovar() {
        long ahora = System.nanoTime();
        usos.forEach((a, uso) -> {
            if (ahora - uso > OLVIDO) {
                usos.remove(a, uso);
                estados.remove(a);
            }
        });
        List<AmbitoAcceso> l = List.copyOf(estados.keySet());
        if (l.isEmpty()) {
            return;
        }
        try {
            consultar(l);
        } catch (RuntimeException e) { // cada una sirve hasta su vencimiento, no más
            LOG.log(System.Logger.Level.WARNING, "no se pudo renovar la autorización de la aplicación", e);
        }
    }

    private List<Optional<Autorizacion>> consultar(List<AmbitoAcceso> l) {
        long gen = reloj.incrementAndGet(); // número de esta consulta, tomado antes de salir a la red
        long antes = System.nanoTime(); // la vigencia se cuenta desde que se pregunta, con el reloj de aquí
        List<Optional<Autorizacion>> r = gobierno.autorizar(l);
        for (int i = 0; i < l.size(); i++) {
            AmbitoAcceso a = l.get(i);
            Optional<Autorizacion> opt = r.get(i);
            long vence = opt.map(x -> antes + x.vigencia().toNanos()).orElse(antes);
            Estado propuesto = new Estado(opt.orElse(null), vence, gen);
            // Solo prevalece la respuesta de la consulta más reciente: una que se pidió antes (gen menor) nunca
            // pisa a otra más nueva, aunque llegue después. La denegación deja lápida en vez de borrar.
            estados.merge(a, propuesto, (viejo, nuevo) -> nuevo.gen() > viejo.gen() ? nuevo : viejo);
        }
        return r;
    }
}
