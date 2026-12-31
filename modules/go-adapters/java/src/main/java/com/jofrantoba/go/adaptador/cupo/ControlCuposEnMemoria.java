package com.jofrantoba.go.adaptador.cupo;

import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * {@link ControlCupos} en memoria (una sola JVM), con las mismas reglas que {@link ControlCuposValkey};
 * los permisos no vencen porque aquí no hay réplicas que puedan caerse. Para dev/test.
 */
public final class ControlCuposEnMemoria implements ControlCupos {

    private static final class Cuenta {
        final Map<String, String> permisos = new HashMap<>(); // permiso → participante
        final Set<String> cerrando = new HashSet<>();
        final Map<String, Long> esperan = new HashMap<>();    // participante → hasta cuándo

        int total() {
            return permisos.size() + cerrando.size();
        }

        long de(String participante) {
            return permisos.values().stream().filter(participante::equals).count();
        }
    }

    private final long limite;
    private final Map<String, Cuenta> cuentas = new HashMap<>();

    public ControlCuposEnMemoria(long limite) {
        if (limite < 1) {
            throw new IllegalArgumentException("el límite de cupo debe ser >= 1");
        }
        this.limite = limite;
    }

    private Cuenta cuenta(String empresa) {
        Cuenta c = cuentas.computeIfAbsent(empresa, k -> new Cuenta());
        c.esperan.values().removeIf(hasta -> hasta - System.nanoTime() <= 0);
        return c;
    }

    @Override
    public synchronized boolean adquirir(String empresa, String participante, String permiso) {
        Cuenta c = cuenta(empresa);
        long mias = c.de(participante);
        long antes = c.esperan.keySet().stream().filter(q -> !q.equals(participante) && c.de(q) < mias).count();
        if (c.total() + antes < limite) {
            c.permisos.put(permiso, participante);
            c.esperan.remove(participante);
            return true;
        }
        c.esperan.put(participante, System.nanoTime() + ControlCuposValkey.ANOTADO_EN_ESPERA.toNanos());
        return false;
    }

    @Override
    public synchronized boolean renovar(String empresa, String participante, Collection<String> permisos) {
        Cuenta c = cuenta(empresa);
        permisos.forEach(p -> c.permisos.put(p, participante));
        return c.permisos.size() > limite || c.esperan.keySet().stream().anyMatch(q -> !q.equals(participante));
    }

    @Override
    public synchronized boolean ceder(String empresa, String participante, String permiso,
                                      boolean ociosa, boolean turnoCumplido) {
        Cuenta c = cuenta(empresa);
        long mias = c.de(participante);
        long falta = c.esperan.keySet().stream().filter(q -> !q.equals(participante)
                && (ociosa || mias >= c.de(q) + 2 || (turnoCumplido && c.de(q) == 0))).count();
        long libres = Math.max(0, limite - c.permisos.size());
        if (c.permisos.size() <= limite && falta <= libres) {
            return false;
        }
        c.permisos.remove(permiso);
        c.cerrando.add(permiso);
        return true;
    }

    @Override
    public synchronized void liberar(String empresa, String participante, String permiso) {
        Cuenta c = cuenta(empresa);
        c.permisos.remove(permiso);
        c.cerrando.remove(permiso);
    }

    @Override
    public synchronized long enUso(String empresa) {
        return cuenta(empresa).total();
    }

    @Override
    public Duration vigencia() {
        return ControlCuposValkey.VIGENCIA;
    }
}
