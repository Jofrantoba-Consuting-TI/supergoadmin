package com.jofrantoba.go.cp.adaptador;

import com.jofrantoba.go.contracts.dto.CredencialEnUso;
import com.jofrantoba.go.contracts.puerto.SoloPruebas;
import com.jofrantoba.go.contracts.puerto.RegistroGeneracion;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** {@link RegistroGeneracion} en memoria: una sola instancia o pruebas. Con réplicas, usar Valkey. */
public final class RegistroGeneracionEnMemoria implements RegistroGeneracion, SoloPruebas {

    private static final String SEP = "\u001f";

    private final Map<String, Long> generaciones = new HashMap<>();
    private final Map<String, CredencialEnUso> usos = new HashMap<>();
    private final Map<String, Long> cierres = new HashMap<>();
    private final Map<String, Long> turnos = new HashMap<>();

    @Override
    public synchronized long actual(String empresa, String rol) {
        return generaciones.getOrDefault(empresa + SEP + rol, 0L);
    }

    @Override
    public synchronized long avanzar(String empresa, String rol) {
        long nueva = Math.max(actual(empresa, rol) + 1, System.currentTimeMillis());
        generaciones.put(empresa + SEP + rol, nueva);
        return nueva;
    }

    @Override
    public synchronized boolean registrar(CredencialEnUso uso) {
        if (uso.generacion() < actual(uso.empresa(), uso.rol())) {
            return false;
        }
        usos.put(uso.id(), uso);
        return true;
    }

    @Override
    public synchronized void retirar(CredencialEnUso uso) {
        usos.remove(uso.id());
    }

    @Override
    public synchronized List<CredencialEnUso> anteriores(String empresa, String rol, long generacion) {
        return usos.values().stream()
                .filter(u -> u.empresa().equals(empresa) && u.rol().equals(rol) && u.generacion() < generacion)
                .toList();
    }

    @Override
    public synchronized void exigirCierre(String empresa, String rol, long generacion) {
        cierres.merge(empresa + SEP + rol, generacion, Math::max);
    }

    @Override
    public synchronized long cierreExigido(String empresa, String rol) {
        return cierres.getOrDefault(empresa + SEP + rol, 0L);
    }

    @Override
    public synchronized boolean tomarTurno(String empresa, String rol, Duration vigencia) {
        long ahora = System.nanoTime();
        Long vence = turnos.get(empresa + SEP + rol);
        if (vence != null && vence - ahora > 0) {
            return false;
        }
        turnos.put(empresa + SEP + rol, ahora + vigencia.toNanos());
        return true;
    }
}
