package com.jofrantoba.go.cp.adaptador;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.puerto.SoloPruebas;
import com.jofrantoba.go.contracts.puerto.RegistroConcesion;
import com.jofrantoba.go.crypto.GoSym1;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Adaptador Control-Out de {@link RegistroConcesion} para dev/test. Es <b>fiel al
 * contrato</b> del adaptador Valkey:
 * <ul>
 *   <li>la concesion se guarda <b>cifrada</b> (AES-256-GCM + AAD, via {@code go-crypto});</li>
 *   <li>la llave es <b>HMAC(kIndex, token)</b> — el token <b>nunca</b> es la llave (GO-01);</li>
 *   <li>la entrada expira por TTL (como {@code GETEX} en Valkey).</li>
 * </ul>
 * Se reemplaza por el adaptador Valkey sin tocar Process.
 */
public final class RegistroConcesionCifradoEnMemoria implements RegistroConcesion, SoloPruebas {

    private static final SecureRandom RNG = new SecureRandom();

    private record Entrada(byte[] nonce, byte[] aad, byte[] sellado, Instant expira) {
    }

    private final Map<String, Entrada> almacen = new ConcurrentHashMap<>();
    private final byte[] kIndex;
    private final byte[] kSeal;

    /** @param kIndex llave HMAC del indice ciego; @param kSeal llave AES-256 (32 bytes) */
    public RegistroConcesionCifradoEnMemoria(byte[] kIndex, byte[] kSeal) {
        this.kIndex = kIndex.clone();
        this.kSeal = kSeal.clone();
    }

    @Override
    public void guardar(Concesion c, String tokenOpaco, Duration ttl) {
        byte[] nonce = new byte[12];
        RNG.nextBytes(nonce);
        byte[] aad = (c.empresa() + "|concesion").getBytes(StandardCharsets.UTF_8);
        byte[] sellado = GoSym1.seal(kSeal, nonce, aad, SerializadorConcesion.aBytes(c));
        almacen.put(indice(tokenOpaco), new Entrada(nonce, aad, sellado, c.expiraEn()));
    }

    @Override
    public Optional<Concesion> resolver(String tokenOpaco) {
        String idx = indice(tokenOpaco);
        Entrada e = almacen.get(idx);
        if (e == null) {
            return Optional.empty();
        }
        if (e.expira().isBefore(Instant.now())) {
            almacen.remove(idx); // TTL: limpia la entrada expirada
            return Optional.empty();
        }
        byte[] plano = GoSym1.open(kSeal, e.nonce(), e.aad(), e.sellado());
        return Optional.of(SerializadorConcesion.deBytes(plano));
    }

    @Override
    public void revocar(String tokenOpaco) {
        almacen.remove(indice(tokenOpaco));
    }

    private String indice(String token) {
        return GoSym1.toHex(GoSym1.blindIndex(kIndex, token.getBytes(StandardCharsets.UTF_8)));
    }

    // --- solo para pruebas: confirma que NADA se guarda en claro ---
    public boolean algunBlobContieneTexto(String needle) {
        byte[] n = needle.getBytes(StandardCharsets.UTF_8);
        for (Entrada e : almacen.values()) {
            if (contiene(e.sellado(), n)) {
                return true;
            }
        }
        return false;
    }

    private static boolean contiene(byte[] hay, byte[] needle) {
        if (needle.length == 0 || hay.length < needle.length) {
            return false;
        }
        outer:
        for (int i = 0; i + needle.length <= hay.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }
}
