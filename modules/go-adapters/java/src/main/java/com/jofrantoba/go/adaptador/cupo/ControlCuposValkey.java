package com.jofrantoba.go.adaptador.cupo;

import redis.clients.jedis.JedisPooled;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.ToLongFunction;

/**
 * {@link ControlCupos} <b>de todo el clúster</b> sobre Valkey: un conjunto ordenado por empresa
 * ({@code {prefijo}{empresa}:cupo}) cuyo puntaje es el vencimiento, con la hora de Valkey. Clave,
 * formato y scripts son <b>los mismos en Java y .NET</b>: réplicas de ambos comparten el límite.
 *
 * <pre>
 * p:{participante}|{permiso}   conexión abierta o abriéndose
 * c:{permiso}                  conexión cerrándose: aún cuenta
 * r:{permiso}                  incierta: su réplica dejó de responder; cuenta y no vence
 * e:{participante}             alguien espera un lugar
 * </pre>
 *
 * <p>{@code …:cupo:vencidos} anota a los participantes a los que se les venció un permiso con sesión; cualquier llamada
 * suya los borra de ahí. Así el conciliador distingue a quien dejó de renovar de quien sigue vivo (P0-02).
 *
 * <p>Un permiso vencido pasa a incierto si se anotó su sesión ({@code …:cupo:sesiones}, permiso →
 * {@link SesionBd}). Lo libera {@link ConciliadorCupos} al comprobar el cierre, o vuelve a ser normal
 * si la réplica reaparece. También queda incierto el lugar de una conexión que falló al abrir o al cerrar.
 *
 * <p>Con retención, si Valkey pierde su contenido (reinicio sin persistencia, {@code FLUSHALL}) nadie abre durante
 * una vigencia: es lo que tardan las réplicas vivas en volver a anotar lo suyo. La marca es
 * {@code {prefijo}cupos:epoca}; al estrenar un Valkey, {@link #declararLibroNuevo} evita la espera.
 *
 * <p>Con Valkey caído no se abren conexiones nuevas; las abiertas siguen sirviendo y se vuelven a
 * anotar al regresar.
 */
public final class ControlCuposValkey implements ControlCupos {

    static final Duration VIGENCIA = Duration.ofSeconds(15);
    static final Duration ANOTADO_EN_ESPERA = Duration.ofMillis(500);
    /** El servidor de BD tarda un instante en retirar la sesión después de que el cliente la cierra. */
    private static final Duration GRACIA_CIERRE = Duration.ofMillis(200);

    // KEYS: 1 cupo, 2 sesiones, 3 ámbitos con sesiones, 4 época, 5 relevos, 6 vencidos. ARGV: 1 participante, 2 límite.
    // Deja: n, cerrando, tiene[participante], esperan, mias. Quien llama deja de constar como vencido.
    private static final String LUA_CONTAR = """
            local K, H, yo, limite = KEYS[1], KEYS[2], ARGV[1], tonumber(ARGV[2])
            local t = redis.call('time')
            local ahora = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            local function anotar(m, ms) return redis.call('zadd', K, string.format('%.0f', ahora + tonumber(ms)), m) end
            local function caducar(ms)
              if redis.call('hlen', H) > 0 then redis.call('persist', K) else redis.call('pexpire', K, ms); redis.call('del', KEYS[6]) end
            end
            for _, m in ipairs(redis.call('zrangebyscore', K, '-inf', string.format('%.0f', ahora))) do
              local quien, permiso = string.match(m, '^p:([^|]*)|(.*)$')
              permiso = permiso or string.match(m, '^c:(.*)$')
              if permiso and redis.call('hexists', H, permiso) == 1 then
                redis.call('zadd', K, '+inf', 'r:' .. permiso)
                if quien then redis.call('hset', KEYS[6], quien, '1') end
              end
            end
            redis.call('zremrangebyscore', K, '-inf', string.format('%.0f', ahora))
            if yo ~= '' then redis.call('hdel', KEYS[6], yo) end
            local n, cerrando, tiene, esperan = 0, 0, {}, {}
            for _, m in ipairs(redis.call('zrange', K, 0, -1)) do
              local tipo, quien = string.match(m, '^(%a):([^|]*)')
              if tipo == 'e' then
                if quien ~= yo then esperan[#esperan + 1] = quien end
              else
                n = n + 1
                if tipo == 'c' then cerrando = cerrando + 1 elseif tipo == 'p' then tiene[quien] = (tiene[quien] or 0) + 1 end
              end
            end
            local mias = tiene[yo] or 0
            """;

    // ARGV: 3 permiso, 4 vigencia, 5 cuánto dura la anotación en espera, 6 con retención, 7 generación.
    //  -1: en cuarentena. -2: este participante fue relevado (su generación quedó atrás): no abre.
    private static final String LUA_ADQUIRIR = LUA_CONTAR + """
            local relevo = redis.call('hget', KEYS[5], yo)
            if relevo and tonumber(ARGV[7]) < tonumber(relevo) then return -2 end
            if ARGV[6] == '1' then
              local desde = redis.call('get', KEYS[4])
              if not desde then
                desde = string.format('%.0f', ahora + tonumber(ARGV[4]))
                redis.call('set', KEYS[4], desde)
              end
              if ahora < tonumber(desde) then return -1 end
            end
            local antes = 0
            for _, q in ipairs(esperan) do if (tiene[q] or 0) < mias then antes = antes + 1 end end
            local concede = n + antes < limite
            if concede then
              anotar('p:' .. yo .. '|' .. ARGV[3], ARGV[4])
              redis.call('zrem', K, 'e:' .. yo)
            else
              anotar('e:' .. yo, ARGV[5])
            end
            if concede or redis.call('pttl', K) < tonumber(ARGV[5]) then caducar(tonumber(ARGV[4]) * 2) end
            return concede and 1 or 0
            """;

    // ARGV: 3 vigencia, 4 ámbito, 5 generación, 6.. permiso y sesión (vacía si no se anota).
    //  -1: este participante fue relevado, no reanota nada. Una que aún se abre y perdió su lugar no lo recupera.
    private static final String LUA_RENOVAR = LUA_CONTAR + """
            local relevo = redis.call('hget', KEYS[5], yo)
            if relevo and tonumber(ARGV[5]) < tonumber(relevo) then return -1 end
            for i = 6, #ARGV, 2 do
              local p, s = 'p:' .. yo .. '|' .. ARGV[i], ARGV[i + 1]
              if string.sub(s, 1, 1) ~= 'a' or redis.call('zscore', K, p) or redis.call('zscore', K, 'r:' .. ARGV[i]) then
                n = n + anotar(p, ARGV[3]) - redis.call('zrem', K, 'r:' .. ARGV[i])
                if s ~= '' then
                  redis.call('hset', H, ARGV[i], s)
                  redis.call('sadd', KEYS[3], ARGV[4])
                end
              end
            end
            if #ARGV > 5 then caducar(tonumber(ARGV[3]) * 2) end
            return (#esperan > 0 or n - cerrando > limite) and 1 or 0
            """;

    // ARGV: 3 permiso, 4 ociosa, 5 turno cumplido, 6 vigencia. No cede si ya hay lugares para todos.
    private static final String LUA_CEDER = LUA_CONTAR + """
            local falta = 0
            for _, q in ipairs(esperan) do
              local suyas = tiene[q] or 0
              if ARGV[4] == '1' or mias >= suyas + 2 or (ARGV[5] == '1' and suyas == 0) then falta = falta + 1 end
            end
            local abiertas = n - cerrando
            if abiertas <= limite and falta <= limite - abiertas then return 0 end
            redis.call('zrem', K, 'p:' .. yo .. '|' .. ARGV[3])
            anotar('c:' .. ARGV[3], ARGV[6])
            return 1
            """;

    // ARGV: 3 permiso, 4 gracia, 5 vigencia.
    private static final String LUA_LIBERAR = LUA_CONTAR + """
            redis.call('hdel', H, ARGV[3])
            if redis.call('zrem', K, 'p:' .. yo .. '|' .. ARGV[3], 'c:' .. ARGV[3], 'r:' .. ARGV[3]) > 0 then
              anotar('c:' .. ARGV[3], ARGV[4])
            end
            if redis.call('pttl', K) < 0 then caducar(tonumber(ARGV[5]) * 2) end
            return 1
            """;

    // ARGV: 3 permiso.
    private static final String LUA_DESCARTAR = LUA_CONTAR + "return redis.call('zrem', K, 'p:' .. yo .. '|' .. ARGV[3])";

    // ARGV: 3 permiso, 4 sesión, 5 ámbito, 6 generación. Si el permiso venció o el participante fue relevado, no abre.
    private static final String LUA_ABRIENDO = LUA_CONTAR + """
            local relevo = redis.call('hget', KEYS[5], yo)
            if relevo and tonumber(ARGV[6]) < tonumber(relevo) then return 0 end
            if not redis.call('zscore', K, 'p:' .. yo .. '|' .. ARGV[3]) then return 0 end
            redis.call('hset', H, ARGV[3], ARGV[4])
            redis.call('sadd', KEYS[3], ARGV[5])
            redis.call('persist', K)
            return 1
            """;

    // ARGV: 3 permiso, 4 sesión.
    private static final String LUA_ABIERTA = LUA_CONTAR + """
            if redis.call('hexists', H, ARGV[3]) == 0 then return 0 end
            redis.call('hset', H, ARGV[3], ARGV[4])
            return 1
            """;

    // ARGV: 3 permiso, 4 sesión, 5 ámbito, 6 generación. Un participante relevado solo conserva lugares que aún tenga:
    //  no vuelve a ocupar uno que el conciliador ya devolvió.
    private static final String LUA_DUDOSO = LUA_CONTAR + """
            local relevo = redis.call('hget', KEYS[5], yo)
            if relevo and tonumber(ARGV[6]) < tonumber(relevo) and not redis.call('zscore', K, 'p:' .. yo .. '|' .. ARGV[3])
                and not redis.call('zscore', K, 'c:' .. ARGV[3]) and not redis.call('zscore', K, 'r:' .. ARGV[3]) then
              return 0
            end
            redis.call('zrem', K, 'p:' .. yo .. '|' .. ARGV[3], 'c:' .. ARGV[3])
            redis.call('zadd', K, '+inf', 'r:' .. ARGV[3])
            redis.call('hset', H, ARGV[3], ARGV[4])
            redis.call('sadd', KEYS[3], ARGV[5])
            redis.call('persist', K)
            return 1
            """;

    // ARGV: 3 ámbito. Devuelve permiso, tipo y sesión de cada una; una sesión sin permiso cuenta como incierta.
    private static final String LUA_SESIONES = LUA_CONTAR + """
            local tipos = {}
            for _, m in ipairs(redis.call('zrange', K, 0, -1)) do
              local tipo, resto = string.match(m, '^(%a):(.*)$')
              if tipo == 'p' then tipos[string.match(resto, '|(.*)$')] = tipo elseif tipo ~= 'e' then tipos[resto] = tipo end
            end
            local h, r = redis.call('hgetall', H), {}
            for i = 1, #h, 2 do
              if not tipos[h[i]] then tipos[h[i]] = 'r'; redis.call('zadd', K, '+inf', 'r:' .. h[i]) end
              r[#r + 1] = h[i]; r[#r + 1] = tipos[h[i]]; r[#r + 1] = h[i + 1]
            end
            if #h == 0 then redis.call('srem', KEYS[3], ARGV[3]) end
            return r
            """;

    // ARGV: 3 vigencia, 4 generación para relevar, 5.. permiso y participante. Solo libera los que siguen inciertos.
    //  En el mismo paso releva (P0-02) a cada participante de los liberados que dejó de renovar (consta como vencido) y
    //  no tiene permisos vigentes ni espera: si reaparece, no vuelve a ocupar esos lugares. Devuelve libres y relevados.
    private static final String LUA_LIBERAR_INCIERTOS = LUA_CONTAR + """
            local espera = {}
            for _, q in ipairs(esperan) do espera[q] = true end
            local libres, vistos, relevados = 0, {}, {}
            for i = 5, #ARGV, 2 do
              local q = ARGV[i + 1]
              if redis.call('zrem', K, 'r:' .. ARGV[i]) == 1 then
                redis.call('hdel', H, ARGV[i])
                libres = libres + 1
                if q ~= '' and not vistos[q] then
                  vistos[q] = true
                  if not tiene[q] and not espera[q] and redis.call('hexists', KEYS[6], q) == 1 then
                    redis.call('hset', KEYS[5], q, ARGV[4])
                    redis.call('hdel', KEYS[6], q)
                    relevados[#relevados + 1] = q
                  end
                end
              end
            end
            if redis.call('pttl', K) == -1 then caducar(tonumber(ARGV[3]) * 2) end
            table.insert(relevados, 1, libres)
            return relevados
            """;

    private static final String LUA_CONTADAS = LUA_CONTAR + "return n";

    // ARGV: 3 nueva generación, mayor que cualquiera vigente. Releva al participante ARGV[1]: sus anotaciones vencen.
    private static final String LUA_FENCER = "redis.call('hset', KEYS[5], ARGV[1], ARGV[3]); return 1";

    private static final System.Logger LOG = System.getLogger(ControlCuposValkey.class.getName());

    private final JedisPooled jedis;
    private final ToLongFunction<String> limites;
    private final String prefijo;
    private final Duration vigencia;
    private final boolean retiene;
    private final boolean limiteFijo;
    private final Map<String, SesionBd> sesiones = new ConcurrentHashMap<>(); // las de esta réplica, por ámbito y permiso
    private volatile Long generacion; // de esta instancia; una posterior (mayor) releva a una anterior

    /** Permisos con vigencia de 15 s sin renovarse. */
    public ControlCuposValkey(JedisPooled jedis, long limite, String prefijo) {
        this(jedis, limite, prefijo, VIGENCIA);
    }

    /** @param limites límite de cada empresa; ver {@link LimitesDefinidos} */
    public ControlCuposValkey(JedisPooled jedis, ToLongFunction<String> limites, String prefijo) {
        this(jedis, limites, prefijo, VIGENCIA, false, false);
    }

    /** @param vigencia lo que tarda en liberarse el cupo de una réplica caída; al menos 1 s */
    public ControlCuposValkey(JedisPooled jedis, long limite, String prefijo, Duration vigencia) {
        this(jedis, igualParaTodas(limite), prefijo, vigencia, false, true);
    }

    /**
     * Lo mismo, pero el lugar de una réplica que deja de responder <b>no se libera a ciegas</b>: sigue ocupado hasta
     * que {@link ConciliadorCupos} compruebe en la BD que su sesión se cerró. Sin un conciliador en marcha esos
     * lugares no vuelven, y el cupo se va agotando.
     */
    public ControlCuposValkey reteniendoInciertos() {
        return new ControlCuposValkey(jedis, limites, prefijo, vigencia, true, limiteFijo);
    }

    private ControlCuposValkey(JedisPooled jedis, ToLongFunction<String> limites, String prefijo, Duration vigencia,
                               boolean retiene, boolean limiteFijo) {
        this.retiene = retiene;
        this.limiteFijo = limiteFijo;
        if (vigencia.toMillis() < 1000) {
            throw new IllegalArgumentException("la vigencia de los permisos debe ser de al menos 1 s");
        }
        this.jedis = jedis;
        this.limites = limites;
        this.prefijo = prefijo;
        this.vigencia = vigencia;
    }

    static ToLongFunction<String> igualParaTodas(long limite) {
        exigir(limite);
        return empresa -> limite;
    }

    static long exigir(long limite) {
        if (limite < 1) {
            throw new IllegalArgumentException("el límite de cupo debe ser >= 1");
        }
        return limite;
    }

    private long evaluar(String lua, String empresa, String participante, String... resto) {
        return (Long) ejecutar(lua, empresa, participante, exigir(limites.applyAsLong(empresa)), resto);
    }

    private Object ejecutar(String lua, String empresa, String participante, long limite, String... resto) {
        List<String> args = new ArrayList<>(List.of(participante, String.valueOf(limite)));
        args.addAll(List.of(resto));
        String clave = prefijo + empresa + ":cupo";
        return jedis.eval(lua, List.of(clave, clave + ":sesiones", claveAmbitos(), claveEpoca(), clave + ":gen",
                clave + ":vencidos"), args);
    }

    /**
     * La generación de esta instancia, una sola vez, monótona en todo el clúster (Valkey {@code INCR}). Una instancia
     * construida después tiene una generación mayor, así que releva a las anteriores del mismo participante.
     */
    private long generacion() {
        Long g = generacion;
        if (g == null) {
            synchronized (this) {
                if (generacion == null) {
                    generacion = jedis.incr(prefijo + "cupos:gen-seq");
                }
                g = generacion;
            }
        }
        return g;
    }

    private String claveAmbitos() {
        return prefijo + "cupos";
    }

    private String claveEpoca() {
        return prefijo + "cupos:epoca";
    }

    /**
     * Para operaciones: declara que ninguna aplicación tiene conexiones abiertas, por ejemplo al estrenar un Valkey.
     * Quita la espera de una vigencia que sigue a encontrarlo vacío. No borra lo que ya hubiera anotado.
     */
    public void declararLibroNuevo() {
        jedis.set(claveEpoca(), "0");
    }

    @Override
    public boolean retiene() {
        return retiene;
    }

    @Override
    public List<String> problemasProduccion() {
        List<String> faltan = new ArrayList<>();
        if (!retiene) {
            faltan.add("el cupo libera a ciegas los lugares de las réplicas caídas (falta reteniendoInciertos)");
        }
        if (limiteFijo) {
            faltan.add("el límite del cupo está fijo en cada réplica (falta LimitesDefinidos)");
        }
        String info = (String) jedis.eval("return redis.call('info', 'memory') .. redis.call('info', 'persistence')");
        if (!info.contains("maxmemory_policy:noeviction")) {
            faltan.add("Valkey puede desalojar claves del cupo (falta maxmemory-policy noeviction)");
        }
        if (!info.contains("aof_enabled:1")) {
            faltan.add("Valkey no guarda el cupo en disco (falta appendonly yes)");
        }
        return faltan;
    }

    private static String propia(String empresa, String permiso) {
        return empresa + '|' + permiso;
    }

    private static String ms(Duration d) {
        return String.valueOf(d.toMillis());
    }

    @Override
    public boolean adquirir(String empresa, String participante, String permiso) {
        long r = evaluar(LUA_ADQUIRIR, empresa, participante, permiso, ms(vigencia), ms(ANOTADO_EN_ESPERA), retiene ? "1" : "0",
                String.valueOf(generacion()));
        if (r == -2) {
            LOG.log(System.Logger.Level.WARNING, "este participante del cupo fue relevado: no se abre (lo hará una instancia nueva)");
        } else if (r < 0) {
            LOG.log(System.Logger.Level.WARNING, "Valkey no tenía registro de cupos: no se abre hasta que las réplicas anoten lo suyo");
        }
        return r == 1;
    }

    @Override
    public boolean renovar(String empresa, String participante, Collection<String> permisos) {
        List<String> args = new ArrayList<>(List.of(ms(vigencia), empresa, String.valueOf(generacion())));
        for (String p : permisos) {
            SesionBd s = sesiones.get(propia(empresa, p));
            args.add(p);
            args.add(s == null ? "" : s.texto(participante));
        }
        long r = evaluar(LUA_RENOVAR, empresa, participante, args.toArray(String[]::new));
        if (r == -1) {
            LOG.log(System.Logger.Level.WARNING, "este participante del cupo fue relevado: sus permisos vencerán y se conciliarán");
        }
        return r == 1;
    }

    @Override
    public boolean ceder(String empresa, String participante, String permiso, boolean ociosa, boolean turnoCumplido) {
        return evaluar(LUA_CEDER, empresa, participante, permiso, ociosa ? "1" : "0", turnoCumplido ? "1" : "0",
                ms(vigencia)) == 1;
    }

    @Override
    public void liberar(String empresa, String participante, String permiso) {
        sesiones.remove(propia(empresa, permiso));
        ejecutar(LUA_LIBERAR, empresa, participante, 1, permiso, ms(GRACIA_CIERRE), ms(vigencia)); // aunque no se sepa el límite
    }

    @Override
    public void descartar(String empresa, String participante, String permiso) {
        ejecutar(LUA_DESCARTAR, empresa, participante, 1, permiso);
    }

    @Override
    public void abriendo(String empresa, String participante, String permiso, SesionBd sesion) {
        if (!retiene) {
            return;
        }
        if ((Long) ejecutar(LUA_ABRIENDO, empresa, participante, 1, permiso, sesion.texto(participante), empresa,
                String.valueOf(generacion())) == 0) {
            throw new IllegalStateException("el permiso de cupo venció o el participante fue relevado antes de abrir la conexión");
        }
        sesiones.put(propia(empresa, permiso), sesion);
    }

    @Override
    public boolean abierta(String empresa, String participante, String permiso) {
        SesionBd s = sesiones.get(propia(empresa, permiso));
        if (s == null) {
            return true;
        }
        if ((Long) ejecutar(LUA_ABIERTA, empresa, participante, 1, permiso, s.yaAbierta().texto(participante)) == 0) {
            return false;
        }
        sesiones.replace(propia(empresa, permiso), s.yaAbierta()); // después: hasta aquí, renovar no la recuperaría
        return true;
    }

    @Override
    public void dudoso(String empresa, String participante, String permiso) {
        SesionBd s = sesiones.get(propia(empresa, permiso));
        if (s == null) { // no retiene, o no se llegó a anotar que se abriría
            liberar(empresa, participante, permiso);
            return;
        }
        ejecutar(LUA_DUDOSO, empresa, participante, 1, permiso, s.texto(participante), empresa, String.valueOf(generacion()));
        sesiones.remove(propia(empresa, permiso));
    }

    /**
     * Una sesión anotada: {@code incierta} si su réplica dejó de responder; {@code vigente} si la renueva.
     * {@code participante} es quien la abrió; vacío si la anotó una versión anterior.
     */
    record Anotada(String permiso, boolean vigente, boolean incierta, SesionBd sesion, String participante) {
    }

    /** Ámbitos que tienen o tuvieron sesiones anotadas. */
    Set<String> ambitos() {
        return jedis.smembers(claveAmbitos());
    }

    List<Anotada> anotadas(String ambito) {
        List<?> r = (List<?>) ejecutar(LUA_SESIONES, ambito, "", 1, ambito);
        List<Anotada> todas = new ArrayList<>();
        for (int i = 0; i < r.size(); i += 3) {
            String tipo = (String) r.get(i + 1);
            String texto = (String) r.get(i + 2);
            todas.add(new Anotada((String) r.get(i), tipo.equals("p"), tipo.equals("r"), SesionBd.deTexto(texto),
                    SesionBd.participanteDe(texto)));
        }
        return todas;
    }

    /** @param relevados participantes relevados en el mismo paso (P0-02) */
    record Liberados(int cuantos, List<String> relevados) {
    }

    /**
     * Libera los lugares inciertos indicados, de permiso a participante, y releva en el mismo paso atómico a los
     * participantes que dejaron de renovar y ya no tienen ningún permiso vigente ni esperan lugar (P0-02).
     */
    Liberados liberarInciertos(String ambito, Map<String, String> permisos) {
        boolean conParticipante = permisos.values().stream().anyMatch(q -> q != null && !q.isEmpty());
        List<String> args = new ArrayList<>(List.of(ms(vigencia),
                conParticipante ? String.valueOf(jedis.incr(prefijo + "cupos:gen-seq")) : "0"));
        permisos.forEach((p, q) -> {
            args.add(p);
            args.add(q == null ? "" : q);
        });
        List<?> r = (List<?>) ejecutar(LUA_LIBERAR_INCIERTOS, ambito, "", 1, args.toArray(String[]::new));
        List<String> relevados = r.subList(1, r.size()).stream().map(String.class::cast).toList();
        if (!relevados.isEmpty()) {
            LOG.log(System.Logger.Level.WARNING, "participantes relevados en {0}: dejaron de renovar y sus sesiones ya no están: {1}",
                    ambito, relevados);
        }
        return new Liberados(((Long) r.get(0)).intValue(), relevados);
    }

    @Override
    public void fencer(String empresa, String participante) {
        // una generación nueva, mayor que la de cualquier instancia viva de este participante: las releva a todas.
        ejecutar(LUA_FENCER, empresa, participante, 1, String.valueOf(jedis.incr(prefijo + "cupos:gen-seq")));
    }

    @Override
    public long enUso(String empresa) {
        return evaluar(LUA_CONTADAS, empresa, "");
    }

    @Override
    public Duration vigencia() {
        return vigencia;
    }
}
