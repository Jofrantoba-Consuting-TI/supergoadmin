package com.jofrantoba.go.adaptador.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.puerto.RegistroConcesion;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * Decorador de {@link RegistroConcesion} con <b>caché local</b> (Caffeine) — T4 · INC-02.
 * Acelera {@code resolver} evitando descifrar/consultar el almacén remoto en cada llamada.
 * <ul>
 *   <li><b>TTL ≤ vigencia</b>: cada entrada expira al expirar la concesión (acotado por
 *       un máximo), así que nunca sirve una concesión caducada;</li>
 *   <li><b>invalidación</b>: {@code revocar}/{@code guardar} escriben a través e invalidan;</li>
 *   <li>la <b>revocación por usuario/empresa</b> (kill switch) la sigue comprobando Process
 *       <i>en fresco</i> tras el acierto de caché — esta caché solo guarda el dato, no la
 *       decisión —, por lo que <b>nunca sirve una concesión revocada</b>.</li>
 * </ul>
 */
public final class RegistroConcesionCache implements RegistroConcesion {

    private final RegistroConcesion delegado;
    private final Cache<String, Concesion> cache;

    public RegistroConcesionCache(RegistroConcesion delegado, Duration ttlMaximo) {
        this.delegado = delegado;
        this.cache = Caffeine.newBuilder()
                .recordStats()
                .expireAfter(new Expiry<String, Concesion>() {
                    @Override public long expireAfterCreate(String k, Concesion c, long now) {
                        return nanosHasta(c, ttlMaximo);
                    }
                    @Override public long expireAfterUpdate(String k, Concesion c, long now, long actual) {
                        return nanosHasta(c, ttlMaximo);
                    }
                    @Override public long expireAfterRead(String k, Concesion c, long now, long actual) {
                        return actual;
                    }
                })
                .build();
    }

    @Override
    public void guardar(Concesion concesion, String tokenOpaco, Duration ttl) {
        delegado.guardar(concesion, tokenOpaco, ttl);
        cache.put(tokenOpaco, concesion); // write-through
    }

    @Override
    public Optional<Concesion> resolver(String tokenOpaco) {
        // Carga atómica por token: un revocar() simultáneo espera a la carga y luego la invalida, así
        // no queda en caché una concesión leída justo antes de revocarse.
        return Optional.ofNullable(cache.get(tokenOpaco, t -> delegado.resolver(t).orElse(null)));
    }

    @Override
    public void revocar(String tokenOpaco) {
        delegado.revocar(tokenOpaco);
        cache.invalidate(tokenOpaco); // invalidación dirigida
    }

    /** Estadísticas de la caché (hit ratio, etc.). */
    public CacheStats estadisticas() {
        return cache.stats();
    }

    private static long nanosHasta(Concesion c, Duration ttlMaximo) {
        long restanteMs = Duration.between(Instant.now(), c.expiraEn()).toMillis();
        long ms = Math.max(0, Math.min(restanteMs, ttlMaximo.toMillis()));
        return ms * 1_000_000L;
    }
}
