package com.jofrantoba.go.cp.adaptador;

import com.jofrantoba.go.contracts.puerto.SoloPruebas;
import com.jofrantoba.go.contracts.puerto.ListaRevocacion;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Adaptador Control-Out de {@link ListaRevocacion} para dev/test: guarda el instante de
 * corte por empresa y por (empresa, usuario), quedándose siempre con el más reciente
 * (monótono). Reemplazable por el adaptador Valkey sin tocar Process.
 */
public final class ListaRevocacionEnMemoria implements ListaRevocacion, SoloPruebas {

    private static final String SEP = "\u001f";

    private final Map<String, Instant> empresas = new ConcurrentHashMap<>();
    private final Map<String, Instant> usuarios = new ConcurrentHashMap<>();

    @Override
    public void revocarEmpresa(String empresa, Instant cuando) {
        empresas.merge(empresa, cuando, ListaRevocacionEnMemoria::masReciente);
    }

    @Override
    public void revocarUsuario(String empresa, String usuarioFinal, Instant cuando) {
        usuarios.merge(empresa + SEP + usuarioFinal, cuando, ListaRevocacionEnMemoria::masReciente);
    }

    @Override
    public Optional<Instant> revocadoEmpresa(String empresa) {
        return Optional.ofNullable(empresas.get(empresa));
    }

    @Override
    public Optional<Instant> revocadoUsuario(String empresa, String usuarioFinal) {
        return Optional.ofNullable(usuarios.get(empresa + SEP + usuarioFinal));
    }

    private static Instant masReciente(Instant a, Instant b) {
        return b.isAfter(a) ? b : a;
    }
}
