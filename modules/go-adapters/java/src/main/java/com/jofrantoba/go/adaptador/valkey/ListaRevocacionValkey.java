package com.jofrantoba.go.adaptador.valkey;

import com.jofrantoba.go.contracts.puerto.ListaRevocacion;

import redis.clients.jedis.JedisPooled;

import java.time.Instant;
import java.util.Optional;

/**
 * Adaptador Control-Out de {@link ListaRevocacion} sobre <b>Valkey</b> (HAB-07):
 * guarda el instante de corte (epochMillis) por empresa y por (empresa, usuario). El
 * corte es <b>monótono</b> (solo sube). Revocar es O(1) y la propagación es inmediata:
 * la siguiente resolución ya ve el corte (GO-18, &lt; 5 s).
 */
public final class ListaRevocacionValkey implements ListaRevocacion {

    private static final String SEP = "\u001f";

    private final JedisPooled jedis;
    private final String prefijo;

    public ListaRevocacionValkey(JedisPooled jedis, String prefijo) {
        this.jedis = jedis;
        this.prefijo = prefijo;
    }

    @Override
    public void revocarEmpresa(String empresa, Instant cuando) {
        subirCorte(claveEmpresa(empresa), cuando);
    }

    @Override
    public void revocarUsuario(String empresa, String usuarioFinal, Instant cuando) {
        subirCorte(claveUsuario(empresa, usuarioFinal), cuando);
    }

    @Override
    public Optional<Instant> revocadoEmpresa(String empresa) {
        return leer(claveEmpresa(empresa));
    }

    @Override
    public Optional<Instant> revocadoUsuario(String empresa, String usuarioFinal) {
        return leer(claveUsuario(empresa, usuarioFinal));
    }

    private void subirCorte(String clave, Instant cuando) {
        Optional<Instant> actual = leer(clave);
        if (actual.isEmpty() || cuando.isAfter(actual.get())) {
            jedis.set(clave, Long.toString(cuando.toEpochMilli()));
        }
    }

    private Optional<Instant> leer(String clave) {
        String v = jedis.get(clave);
        return v == null ? Optional.empty() : Optional.of(Instant.ofEpochMilli(Long.parseLong(v)));
    }

    private String claveEmpresa(String empresa) {
        return prefijo + "empresa:" + empresa;
    }

    private String claveUsuario(String empresa, String usuarioFinal) {
        return prefijo + "usuario:" + empresa + SEP + usuarioFinal;
    }
}
