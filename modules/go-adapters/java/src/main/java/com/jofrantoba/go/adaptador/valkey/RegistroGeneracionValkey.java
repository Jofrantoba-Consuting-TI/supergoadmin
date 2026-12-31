package com.jofrantoba.go.adaptador.valkey;

import com.jofrantoba.go.contracts.dto.CredencialEnUso;
import com.jofrantoba.go.contracts.puerto.RegistroGeneracion;

import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.params.SetParams;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * {@link RegistroGeneracion} <b>compartido entre réplicas</b> sobre Valkey. Avanzar y registrar
 * son scripts Lua: se serializan, de modo que tras avanzar no entra ninguna credencial vieja.
 *
 * <p>La generación es {@code max(anterior + 1, hora en ms)}: sigue creciendo aunque Valkey
 * pierda sus datos. Las claves llevan <i>hash tag</i> para caer en el mismo nodo de un clúster.
 */
public final class RegistroGeneracionValkey implements RegistroGeneracion {

    private static final String SEP = "\u001f";

    private static final String LUA_AVANZAR =
            "local n = math.max(tonumber(redis.call('get', KEYS[1]) or '0') + 1, tonumber(ARGV[1])) "
          + "local s = string.format('%.0f', n) redis.call('set', KEYS[1], s) return s";

    private static final String LUA_REGISTRAR =
            "if tonumber(ARGV[1]) < tonumber(redis.call('get', KEYS[1]) or '0') then return 0 end "
          + "redis.call('hset', KEYS[2], ARGV[2], ARGV[3]) return 1";

    private static final String LUA_EXIGIR_CIERRE = // nunca retrocede
            "if tonumber(ARGV[1]) > tonumber(redis.call('get', KEYS[1]) or '0') then "
          + "redis.call('set', KEYS[1], ARGV[1]) end return 1";

    private final JedisPooled jedis;
    private final String prefijo;

    public RegistroGeneracionValkey(JedisPooled jedis, String prefijo) {
        this.jedis = jedis;
        this.prefijo = prefijo;
    }

    @Override
    public long actual(String empresa, String rol) {
        String v = jedis.get(clave("gen", empresa, rol));
        return v == null ? 0 : Long.parseLong(v);
    }

    @Override
    public long avanzar(String empresa, String rol) {
        return Long.parseLong(jedis.eval(LUA_AVANZAR, List.of(clave("gen", empresa, rol)),
                List.of(Long.toString(System.currentTimeMillis()))).toString());
    }

    @Override
    public boolean registrar(CredencialEnUso u) {
        String valor = String.join(SEP, Long.toString(u.generacion()), u.usuario(),
                u.leaseId() == null ? "" : u.leaseId(), u.replica(), u.destino());
        Object r = jedis.eval(LUA_REGISTRAR,
                List.of(clave("gen", u.empresa(), u.rol()), clave("uso", u.empresa(), u.rol())),
                List.of(Long.toString(u.generacion()), u.id(), valor));
        return Long.valueOf(1).equals(r);
    }

    @Override
    public void retirar(CredencialEnUso u) {
        jedis.hdel(clave("uso", u.empresa(), u.rol()), u.id());
    }

    @Override
    public List<CredencialEnUso> anteriores(String empresa, String rol, long generacion) {
        List<CredencialEnUso> r = new ArrayList<>();
        for (Map.Entry<String, String> e : jedis.hgetAll(clave("uso", empresa, rol)).entrySet()) {
            String[] p = e.getValue().split(SEP, -1);
            long g = Long.parseLong(p[0]);
            if (g < generacion) {
                r.add(new CredencialEnUso(e.getKey(), empresa, rol, g, p[1], p[2], p[3],
                        p.length > 4 ? p[4] : "")); // una versión anterior no lo anotaba
            }
        }
        return r;
    }

    @Override
    public void exigirCierre(String empresa, String rol, long generacion) {
        jedis.eval(LUA_EXIGIR_CIERRE, List.of(clave("cierre", empresa, rol)), List.of(Long.toString(generacion)));
    }

    @Override
    public long cierreExigido(String empresa, String rol) {
        String v = jedis.get(clave("cierre", empresa, rol));
        return v == null ? 0 : Long.parseLong(v);
    }

    @Override
    public boolean tomarTurno(String empresa, String rol, Duration vigencia) {
        return "OK".equals(jedis.set(clave("turno", empresa, rol), "1",
                SetParams.setParams().nx().px(Math.max(1, vigencia.toMillis()))));
    }

    private String clave(String tipo, String empresa, String rol) {
        return prefijo + "rot:" + tipo + ":{" + empresa + SEP + rol + "}";
    }
}
