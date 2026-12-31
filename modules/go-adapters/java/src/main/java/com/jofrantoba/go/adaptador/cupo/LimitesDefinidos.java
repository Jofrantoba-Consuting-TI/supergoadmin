package com.jofrantoba.go.adaptador.cupo;

import com.jofrantoba.go.contracts.dto.Fuentes;
import com.jofrantoba.go.contracts.puerto.RepositorioDefinicionPool;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToLongFunction;

/**
 * Límite de cada fuente de cada empresa, y de cada servidor, según el plano de control, para {@link ControlCuposValkey}. Se relee cada 5 s;
 * si el origen falla sigue el último conocido, y si no hay ninguno no se abren conexiones.
 */
public final class LimitesDefinidos implements ToLongFunction<String> {

    private static final long REFRESCO_NANOS = Duration.ofSeconds(5).toNanos();

    private record Leido(long limite, long en) {
    }

    private final RepositorioDefinicionPool definiciones;
    private final Map<String, Leido> leidos = new ConcurrentHashMap<>();

    public LimitesDefinidos(RepositorioDefinicionPool definiciones) {
        this.definiciones = definiciones;
    }

    @Override
    public long applyAsLong(String ambito) {
        Leido previo = leidos.get(ambito);
        if (previo != null && System.nanoTime() - previo.en() < REFRESCO_NANOS) {
            return previo.limite();
        }
        long limite;
        try {
            limite = definido(ambito);
        } catch (RuntimeException e) {
            if (previo == null) {
                throw e;
            }
            limite = previo.limite();
        }
        leidos.put(ambito, new Leido(limite, System.nanoTime()));
        return limite;
    }

    private long definido(String ambito) {
        String[] s = Fuentes.deAmbitoServidor(ambito).orElse(null);
        if (s != null) {
            return definiciones.limiteServidor(s[0], s[1], Integer.parseInt(s[2]))
                    .orElseThrow(() -> new IllegalStateException("el servidor no tiene límite de conexiones definido"));
        }
        String[] de = Fuentes.deAmbitoCupo(ambito);
        return definiciones.limiteConexiones(de[0], de[1])
                .orElseThrow(() -> new IllegalStateException("la fuente no tiene límite de conexiones definido"));
    }
}
