package com.jofrantoba.go.adaptador.cache;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.puerto.RegistroConcesion;
import com.jofrantoba.go.cp.adaptador.ListaRevocacionEnMemoria;
import com.jofrantoba.go.cp.adaptador.RegistroConcesionCifradoEnMemoria;
import com.jofrantoba.go.cp.proceso.ProcesoConcesion;
import com.jofrantoba.go.cp.proceso.ResultadoEmision;
import com.jofrantoba.go.cp.proceso.RevocarAcceso;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** T4 · Caché local (Caffeine): acelera, respeta TTL e invalidación, y nunca sirve revocada. */
class CacheConcesionTest {

    private static final byte[] K_INDEX = "indice-lab-32-bytes-xxxxxxxxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final byte[] K_SEAL = "sello-lab-32-bytes-aes256-xxxxxx".getBytes(StandardCharsets.UTF_8);

    /** Delegado que cuenta cuántas veces se consulta el almacén (para medir aciertos de caché). */
    private static final class RegistroContador implements RegistroConcesion {
        private final RegistroConcesion inner;
        int resoluciones = 0;
        RegistroContador(RegistroConcesion inner) { this.inner = inner; }
        @Override public void guardar(Concesion c, String t, Duration ttl) { inner.guardar(c, t, ttl); }
        @Override public Optional<Concesion> resolver(String t) { resoluciones++; return inner.resolver(t); }
        @Override public void revocar(String t) { inner.revocar(t); }
    }

    @Test
    void acierto_de_cache_evita_el_almacen() {
        var contador = new RegistroContador(new RegistroConcesionCifradoEnMemoria(K_INDEX, K_SEAL));
        var cache = new RegistroConcesionCache(contador, Duration.ofMinutes(5));
        var proceso = new ProcesoConcesion(cache);

        ResultadoEmision r = proceso.emitir("empresa-a", "lectura", "ana", Duration.ofMinutes(30));
        assertTrue(proceso.resolver(r.tokenOpaco()).isPresent());
        assertTrue(proceso.resolver(r.tokenOpaco()).isPresent());

        assertEquals(0, contador.resoluciones, "guardar hizo write-through; se sirvió de caché");
        assertTrue(cache.estadisticas().hitCount() >= 2);
    }

    @Test
    void miss_carga_del_almacen_y_luego_acierta() {
        var inner = new RegistroConcesionCifradoEnMemoria(K_INDEX, K_SEAL);
        var contador = new RegistroContador(inner);
        var cache = new RegistroConcesionCache(contador, Duration.ofMinutes(5));

        // Se guarda directo en el almacén (sin pasar por la caché) → primer resolver es miss.
        String token = "tok-" + UUID.randomUUID();
        Instant ahora = Instant.now();
        inner.guardar(new Concesion("c-1", "empresa-a", "lectura", "ana", ahora, ahora.plusSeconds(1800)),
                token, Duration.ofMinutes(30));

        assertTrue(cache.resolver(token).isPresent()); // miss -> carga
        assertTrue(cache.resolver(token).isPresent()); // hit
        assertEquals(1, contador.resoluciones, "solo una consulta al almacén; la 2.ª fue acierto");
        assertTrue(cache.estadisticas().hitCount() >= 1);
    }

    @Test
    void nunca_sirve_una_concesion_revocada_aunque_este_cacheada() {
        var cache = new RegistroConcesionCache(
                new RegistroConcesionCifradoEnMemoria(K_INDEX, K_SEAL), Duration.ofMinutes(5));
        var revoc = new ListaRevocacionEnMemoria();
        var proceso = new ProcesoConcesion(cache, revoc);

        ResultadoEmision r = proceso.emitir("empresa-a", "lectura", "ana", Duration.ofMinutes(30));
        assertTrue(proceso.resolver(r.tokenOpaco()).isPresent());

        new RevocarAcceso(revoc).revocarUsuario("empresa-a", "ana");

        // La concesión sigue en caché, pero Process comprueba la revocación en fresco → deniega.
        assertTrue(proceso.resolver(r.tokenOpaco()).isEmpty(), "revocada pese a estar cacheada");
    }

    @Test
    void revocar_token_invalida_la_cache() {
        var cache = new RegistroConcesionCache(
                new RegistroConcesionCifradoEnMemoria(K_INDEX, K_SEAL), Duration.ofMinutes(5));
        var proceso = new ProcesoConcesion(cache);

        ResultadoEmision r = proceso.emitir("empresa-a", "lectura", "ana", Duration.ofMinutes(30));
        assertTrue(proceso.resolver(r.tokenOpaco()).isPresent());

        proceso.revocar(r.tokenOpaco()); // write-through + invalidación
        assertTrue(proceso.resolver(r.tokenOpaco()).isEmpty());
    }

    @Test
    void no_sirve_caducada_por_ttl() throws InterruptedException {
        var cache = new RegistroConcesionCache(
                new RegistroConcesionCifradoEnMemoria(K_INDEX, K_SEAL), Duration.ofMinutes(5));
        var proceso = new ProcesoConcesion(cache);

        ResultadoEmision r = proceso.emitir("empresa-a", "lectura", "ana", Duration.ofMillis(300));
        assertTrue(proceso.resolver(r.tokenOpaco()).isPresent());
        Thread.sleep(500);
        assertTrue(proceso.resolver(r.tokenOpaco()).isEmpty(), "TTL ≤ vigencia: no sirve caducada");
    }
}
