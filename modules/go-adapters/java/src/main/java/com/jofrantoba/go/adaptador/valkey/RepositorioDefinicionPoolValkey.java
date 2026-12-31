package com.jofrantoba.go.adaptador.valkey;

import com.jofrantoba.go.contracts.dto.DefinicionPool;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.dto.Fuentes;
import com.jofrantoba.go.contracts.puerto.RepositorioDefinicionPool;
import com.jofrantoba.go.crypto.GoSym1;
import redis.clients.jedis.JedisPooled;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Supplier;

/**
 * Caché en Valkey de las definiciones, compartida por todas las réplicas (Java y .NET: mismas claves y
 * formato). Un cambio en el origen se ve en 5 s como máximo.
 *
 * <p>Cada valor va <b>sellado y ligado a su clave</b>: quien pueda escribir en Valkey no puede desviar un
 * pool a otro servidor. Si Valkey falla o el valor no abre, se consulta el origen.
 */
public final class RepositorioDefinicionPoolValkey implements RepositorioDefinicionPool {

    private static final System.Logger LOG = System.getLogger(RepositorioDefinicionPoolValkey.class.getName());
    private static final SecureRandom RNG = new SecureRandom();
    private static final String SEP = "\u001f";
    private static final long SEGUNDOS = 5;

    private final RepositorioDefinicionPool origen;
    private final JedisPooled jedis;
    private final byte[] kSeal;
    private final String prefijo;

    public RepositorioDefinicionPoolValkey(RepositorioDefinicionPool origen, JedisPooled jedis, byte[] kSeal,
                                           String prefijo) {
        this.origen = origen;
        this.jedis = jedis;
        this.kSeal = kSeal.clone();
        this.prefijo = prefijo;
    }

    @Override
    public Optional<DefinicionPool> definicion(String empresa, String fuente, String rol) {
        String clave = prefijo + empresa + ":pool:" + fuente + ":" + rol;
        Optional<String> guardada = leer(clave);
        if (guardada.isPresent()) {
            DefinicionPool p = deTexto(guardada.get());
            Descriptor x = p.descriptor();
            // Con ':' en los nombres, dos pools distintos podrían compartir clave: se comprueba de quién es.
            if (x.empresa().equals(empresa) && x.fuente().equals(fuente) && x.rol().equals(rol)) {
                return Optional.of(p);
            }
        }
        Optional<DefinicionPool> d = origen.definicion(empresa, fuente, rol);
        d.ifPresent(x -> guardar(clave, aTexto(x)));
        return d;
    }

    @Override
    public OptionalLong limiteConexiones(String empresa, String fuente) {
        return limite(prefijo + empresa + ":limite:" + fuente, () -> origen.limiteConexiones(empresa, fuente));
    }

    @Override
    public OptionalLong limiteServidor(String motor, String host, int puerto) {
        return limite(prefijo + Fuentes.ambitoServidor(motor, host, puerto) + ":limite",
                () -> origen.limiteServidor(motor, host, puerto));
    }

    private OptionalLong limite(String clave, Supplier<OptionalLong> delOrigen) {
        Optional<String> guardado = leer(clave);
        if (guardado.isPresent()) {
            return OptionalLong.of(Long.parseLong(guardado.get()));
        }
        OptionalLong n = delOrigen.get();
        n.ifPresent(x -> guardar(clave, Long.toString(x)));
        return n;
    }

    private Optional<String> leer(String clave) {
        try {
            byte[] raw = jedis.get(clave.getBytes(StandardCharsets.UTF_8));
            return raw == null ? Optional.empty() : Optional.of(abrir(kSeal, clave, raw));
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "caché de definiciones no disponible; se consulta el origen", e);
            return Optional.empty();
        }
    }

    private void guardar(String clave, String texto) {
        byte[] nonce = new byte[12];
        RNG.nextBytes(nonce);
        try {
            jedis.setex(clave.getBytes(StandardCharsets.UTF_8), SEGUNDOS, sellar(kSeal, clave, nonce, texto));
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "no se pudo guardar la definición en la caché", e);
        }
    }

    static byte[] sellar(byte[] k, String clave, byte[] nonce, String texto) {
        byte[] aad = clave.getBytes(StandardCharsets.UTF_8);
        return MarcoConcesion.empaquetar(nonce, aad, GoSym1.seal(k, nonce, aad, texto.getBytes(StandardCharsets.UTF_8)));
    }

    /** Abre con la clave pedida, no con la que diga el valor: así no sirve copiarlo de otra empresa. */
    static String abrir(byte[] k, String clave, byte[] raw) {
        MarcoConcesion.Desempaquetado d = MarcoConcesion.desempaquetar(raw);
        return new String(GoSym1.open(k, d.nonce(), clave.getBytes(StandardCharsets.UTF_8), d.ciphertext()),
                StandardCharsets.UTF_8);
    }

    static String aTexto(DefinicionPool p) {
        Descriptor d = p.descriptor();
        return String.join(SEP, d.idDescriptor(), d.empresa(), d.rol(), d.motor(), d.host(), Integer.toString(d.puerto()),
                d.baseDatos(), d.modoIdentidad(), d.secretoRef(), Integer.toString(p.tamano()), d.fuente());
    }

    static DefinicionPool deTexto(String s) {
        String[] p = s.split(SEP, -1);
        return new DefinicionPool(new Descriptor(p[0], p[1], p[2], p[3], p[4], Integer.parseInt(p[5]), p[6], p[7], p[8], p[10]),
                Integer.parseInt(p[9]));
    }
}
