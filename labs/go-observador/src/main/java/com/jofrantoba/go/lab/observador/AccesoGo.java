package com.jofrantoba.go.lab.observador;

import com.jofrantoba.go.adaptador.jdbc.FuenteDatosMultiTenantHikari;
import com.jofrantoba.go.adaptador.rotacion.OpcionesRotacion;
import com.jofrantoba.go.adaptador.transporte.ModoTransporte;
import com.jofrantoba.go.adaptador.valkey.RegistroGeneracionValkey;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.CredencialEnUso;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.RegistroGeneracion;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
import com.jofrantoba.go.cp.adaptador.RegistroConcesionCifradoEnMemoria;
import com.jofrantoba.go.cp.proceso.ProcesoConcesion;
import com.jofrantoba.go.sdk.ClienteGo;
import com.jofrantoba.go.sdk.SesionGo;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.JedisPooled;

/**
 * Acceso de una fuente a su BD a traves de GO: nadie configura usuario ni clave.
 *
 * <p>Las consultas (catalogo y slot) usan {@link ClienteGo}. La conexion de replicacion es dedicada y de
 * larga vida, algo que el SDK aun no ofrece: se abre aqui con sus mismos puertos y se anota en el mismo
 * registro de generaciones, para que una rotacion de GO tambien la alcance.
 */
final class AccesoGo implements AutoCloseable {
    private static final Duration SESION = Duration.ofMinutes(1);
    private static JedisPooled jedis;
    private final Config cfg;
    private final Descriptor descriptor;
    private final RegistroGeneracion registro;
    private final FuenteDatosMultiTenantHikari pool;
    private final ClienteGo go;

    AccesoGo(Config cfg) {
        this(cfg, descriptor(cfg));
    }

    /** Para leer filas: otra credencial, distinta de la que lee el log. */
    static AccesoGo deLectura(Config c, String credencial) {
        String rol = "carga-" + c.fuente();
        return new AccesoGo(c, new Descriptor(c.empresa() + "/" + rol, c.empresa(), rol, "POSTGRESQL", c.host(), c.puerto(), c.base(), "SET_ROLE", credencial));
    }

    private AccesoGo(Config cfg, Descriptor descriptor) {
        this.cfg = cfg;
        this.descriptor = descriptor;
        this.registro = registro();
        this.pool = new FuenteDatosMultiTenantHikari((e, r) -> Optional.of(descriptor), d -> Boveda.proveedor().obtener(d),
                new PropagadorIdentidadPostgres(), 1, ModoTransporte.PLANO, null,
                OpcionesRotacion.porDefecto(registro, l -> Boveda.revocador().revocar(l), yo()));
        this.go = ClienteGo.builder().fuente(pool)
                .concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(llave(), llave()))).construir();
    }

    static Descriptor descriptor(Config c) {
        String rol = "cdc-" + c.fuente();
        return new Descriptor(c.empresa() + "/" + rol, c.empresa(), rol, "POSTGRESQL", c.host(), c.puerto(), c.base(), "SET_ROLE", c.credencial());
    }

    static synchronized RegistroGeneracion registro() {
        if (jedis == null) {
            jedis = new JedisPooled(HostAndPort.from(Comun.env("CACHE", "cache:6379")),
                    DefaultJedisClientConfig.builder().connectionTimeoutMillis(1000).socketTimeoutMillis(1000).build());
        }
        return new RegistroGeneracionValkey(jedis, "go:");
    }

    private static byte[] llave() {
        byte[] k = new byte[32];
        new SecureRandom().nextBytes(k);
        return k;
    }

    private static String yo() {
        return "cdc-" + Comun.env("HOSTNAME", "local");
    }

    /** Sesion normal, con identidad propagada; al cerrarla vuelve al pool. */
    SesionGo sesion() {
        return go.abrirSesion(cfg.empresa(), descriptor.rol(), yo(), SESION);
    }

    /** Credencial propia para una conexion de replicacion. Falla si OpenBao o el registro no responden: no se abre nada sin rastro. */
    Credencial pedir() {
        for (int i = 0; ; i++) {
            long gen = registro.actual(cfg.empresa(), descriptor.rol());
            CredencialEfimera c = Boveda.proveedor().obtener(descriptor);
            CredencialEnUso uso = new CredencialEnUso(UUID.randomUUID().toString(), cfg.empresa(), descriptor.rol(), gen, c.usuario(), c.leaseId(), yo());
            boolean vigente = false;
            try {
                vigente = registro.registrar(uso);
            } finally {
                if (!vigente) {
                    c.limpiar();
                    revocar(uso);
                }
            }
            if (vigente) {
                return new Credencial(c, uso);
            }
            if (i == 3) {
                throw new IllegalStateException("la generacion cambia sin parar");
            }
        }
    }

    private static boolean revocar(CredencialEnUso uso) {
        try {
            Boveda.revocador().revocar(uso.leaseId());
            return true;
        } catch (RuntimeException e) {
            Comun.log("credencial sin revocar, vencera sola: " + e.getMessage());
            return false;
        }
    }

    @Override
    public void close() {
        pool.close();
    }

    /** Respalda una sola conexion fisica. Se libera despues de cerrarla. */
    final class Credencial {
        private final CredencialEfimera cred;
        private final CredencialEnUso uso;
        private final Instant relevo;

        private Credencial(CredencialEfimera cred, CredencialEnUso uso) {
            this.cred = cred;
            this.uso = uso;
            this.relevo = Boveda.relevo(cred);
        }

        Connection abrir(Properties p) throws SQLException {
            p.put("user", cred.usuario());
            p.put("password", new String(cred.secreto()));
            try {
                return DriverManager.getConnection(cfg.jdbc(), p);
            } finally {
                p.remove("password");
                cred.limpiar();
            }
        }

        /** Vence pronto o GO roto las credenciales de esta fuente. */
        boolean porCambiar() {
            return Instant.now().isAfter(relevo) || registro.actual(cfg.empresa(), descriptor.rol()) > uso.generacion();
        }

        void liberar() {
            cred.limpiar();
            if (revocar(uso)) { // si no se pudo, sigue anotada: la proxima rotacion la encuentra
                try {
                    registro.retirar(uso);
                } catch (RuntimeException e) {
                    Comun.log("credencial revocada pero aun anotada: " + e.getMessage());
                }
            }
        }
    }
}
