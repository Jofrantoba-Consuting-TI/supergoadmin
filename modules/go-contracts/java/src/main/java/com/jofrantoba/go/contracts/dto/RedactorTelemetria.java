package com.jofrantoba.go.contracts.dto;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Redactor de atributos de telemetría (ADR-019 · D2): cuando hay que adjuntar contexto libre
 * (p.ej. estilo MDC), <b>solo</b> pasan las claves de la <b>allow-list</b> {@code go.*}; cualquier
 * otra clave (un {@code password}, {@code token}, {@code secret}, una URL con credenciales…) se
 * <b>descarta</b>. Es la segunda línea tras los tipos sin secretos: la no-fuga no se confía a la
 * disciplina del desarrollador, se enforza aquí.
 */
public final class RedactorTelemetria {

    /** Claves permitidas en la telemetría operacional. Nada fuera de esto se emite. */
    public static final Set<String> PERMITIDAS = Set.of(
            "go.empresa", "go.rol", "go.operacion", "go.resultado", "go.motor",
            "go.grado", "go.latencia_ms");

    private RedactorTelemetria() {
    }

    /**
     * Devuelve un mapa nuevo con <b>solo</b> las entradas cuya clave está en {@link #PERMITIDAS}.
     * Conserva el orden de inserción. Entradas con valor {@code null} se omiten.
     */
    public static Map<String, String> sanear(Map<String, String> contextoCrudo) {
        Map<String, String> limpio = new LinkedHashMap<>();
        if (contextoCrudo != null) {
            for (Map.Entry<String, String> e : contextoCrudo.entrySet()) {
                if (e.getValue() != null && PERMITIDAS.contains(e.getKey())) {
                    limpio.put(e.getKey(), e.getValue());
                }
            }
        }
        return limpio;
    }

    /** ¿La clave está permitida en telemetría? */
    public static boolean permitida(String clave) {
        return PERMITIDAS.contains(clave);
    }
}
