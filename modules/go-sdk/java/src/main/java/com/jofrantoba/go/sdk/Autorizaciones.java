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

/**
 * Lo que el plano de control autorizó a esta aplicación, mientras siga vigente. Se renueva en segundo plano: abrir una
 * sesión casi nunca espera a la red, y si el plano de control no responde nada se extiende.
 */
final class Autorizaciones {

    private static final System.Logger LOG = System.getLogger(Autorizaciones.class.getName());

    /** Lo que nadie usa deja de renovarse. */
    private static final long OLVIDO = Duration.ofMinutes(10).toNanos();

    private record Estado(Autorizacion autorizacion, long vence) {
    }

    private final ClienteGobierno gobierno;
    private final Map<AmbitoAcceso, Estado> estados = new ConcurrentHashMap<>();
    private final Map<AmbitoAcceso, Long> usos = new ConcurrentHashMap<>();

    Autorizaciones(ClienteGobierno gobierno) {
        this.gobierno = gobierno;
    }

    /** @throws AccesoDenegadoException si el plano de control dice que no */
    Autorizacion exigir(AmbitoAcceso a) {
        Autorizacion v = vigente(a);
        if (v == null) {
            consultar(List.of(a));
            v = vigente(a);
        }
        if (v == null) {
            throw new AccesoDenegadoException("la aplicación no tiene una concesión vigente para "
                    + a.empresa() + "/" + a.servicio() + "/" + a.perfil());
        }
        return v;
    }

    /** {@code null} = denegada, o vencida sin poder renovarla. */
    Autorizacion vigente(AmbitoAcceso a) {
        usos.put(a, System.nanoTime());
        Estado e = estados.get(a);
        return e != null && e.vence - System.nanoTime() > 0 ? e.autorizacion : null;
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

    private void consultar(List<AmbitoAcceso> l) {
        long antes = System.nanoTime(); // la vigencia se cuenta desde que se pregunta, con el reloj de aquí
        List<Optional<Autorizacion>> r = gobierno.autorizar(l);
        for (int i = 0; i < l.size(); i++) {
            AmbitoAcceso a = l.get(i);
            r.get(i).ifPresentOrElse(x -> estados.put(a, new Estado(x, antes + x.vigencia().toNanos())), () -> estados.remove(a));
        }
    }
}
