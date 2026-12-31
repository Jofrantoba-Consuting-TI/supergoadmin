package com.jofrantoba.go.adaptador.valkey;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.puerto.RegistroConcesion;
import com.jofrantoba.go.crypto.GoSym1;

import redis.clients.jedis.JedisPooled;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * Adaptador Control-Out de {@link RegistroConcesion} sobre <b>Valkey</b> (ADR-013):
 * reemplazo directo del adaptador en memoria, sin tocar Process.
 * <ul>
 *   <li>la concesión se guarda <b>cifrada</b> (AES-256-GCM + AAD, {@code go-crypto});</li>
 *   <li>la clave es <b>HMAC(kIndex, token)</b> con prefijo de namespace — el token nunca
 *       es la clave (GO-01);</li>
 *   <li>el TTL lo impone Valkey ({@code SETEX}); al leer se valida expiración (fail-closed).</li>
 * </ul>
 */
public final class RegistroConcesionValkey implements RegistroConcesion {

    private static final SecureRandom RNG = new SecureRandom();

    private final JedisPooled jedis;
    private final byte[] kIndex;
    private final byte[] kSeal;
    private final String prefijo;

    public RegistroConcesionValkey(JedisPooled jedis, byte[] kIndex, byte[] kSeal, String prefijo) {
        this.jedis = jedis;
        this.kIndex = kIndex.clone();
        this.kSeal = kSeal.clone();
        this.prefijo = prefijo;
    }

    @Override
    public void guardar(Concesion c, String tokenOpaco, Duration ttl) {
        byte[] nonce = new byte[12];
        RNG.nextBytes(nonce);
        byte[] aad = (c.empresa() + "|concesion").getBytes(StandardCharsets.UTF_8);
        byte[] ct = GoSym1.seal(kSeal, nonce, aad, MarcoConcesion.serializar(c));
        long segundos = Math.max(1, (long) Math.ceil(ttl.toMillis() / 1000.0));
        jedis.setex(clave(tokenOpaco), segundos, MarcoConcesion.empaquetar(nonce, aad, ct));
    }

    @Override
    public Optional<Concesion> resolver(String tokenOpaco) {
        byte[] raw = jedis.get(clave(tokenOpaco));
        if (raw == null) {
            return Optional.empty(); // expiró (TTL de Valkey) o no existe
        }
        MarcoConcesion.Desempaquetado d = MarcoConcesion.desempaquetar(raw);
        Concesion c = MarcoConcesion.deserializar(GoSym1.open(kSeal, d.nonce(), d.aad(), d.ciphertext()));
        if (c.expiraEn().isBefore(Instant.now())) {
            return Optional.empty(); // defensa: fail-closed aunque Valkey no haya purgado aún
        }
        return Optional.of(c);
    }

    @Override
    public void revocar(String tokenOpaco) {
        jedis.del(clave(tokenOpaco));
    }

    /** Clave binaria: prefijo namespace + HMAC(kIndex, token) en hex. */
    private byte[] clave(String token) {
        String idx = prefijo + GoSym1.toHex(GoSym1.blindIndex(kIndex, token.getBytes(StandardCharsets.UTF_8)));
        return idx.getBytes(StandardCharsets.UTF_8);
    }
}
