package com.jofrantoba.go.gobierno.proceso;

import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.ProveedorCredencial;
import com.jofrantoba.go.contracts.puerto.RevocadorCredencial;
import com.jofrantoba.go.cp.proceso.AccesoDenegadoException;
import com.jofrantoba.go.gobierno.repositorio.Bd;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Entrega credenciales de BD a quien tenga una concesión vigente, y las retira cuando deja de tenerla. Las aplicaciones no
 * reciben permisos en OpenBao: el único que pide credenciales es este servicio.
 *
 * <p>Cada credencial ocupa un lugar en el límite de la base ({@code go_fuente.limite_conexiones}) hasta que se devuelve,
 * se retira o vence. Si el rol de BD se crea con {@code CONNECTION LIMIT 1}, ese límite lo hace cumplir el propio motor.
 */
public final class ProcesoCredenciales {

    /** Lo que tarda como máximo en entregarse: si este proceso muere a la mitad, el lugar se recupera solo. */
    private static final Duration RESERVA = Duration.ofMinutes(1);

    /** La base ya entregó todas las conexiones que admite. */
    public static final class SinLugarException extends RuntimeException {
        SinLugarException(String donde) {
            super("la base " + donde + " llegó a su límite de conexiones");
        }
    }

    private static final String VIGENTE = ProcesoAutorizar.CONCESION_VIGENTE
            + " JOIN go_definicion_pool p ON p.empresa = b.tenant AND p.fuente = b.data_source AND p.rol = b.access_profile";

    private record Permitida(String concesion, Instant concesionExpira, Descriptor descriptor, Long limite) {
    }

    private record Entregada(String id, String lease) {
    }

    private final Bd bd;
    private final ProveedorCredencial proveedor;
    private final RevocadorCredencial revocador;

    public ProcesoCredenciales(Bd bd, ProveedorCredencial proveedor, RevocadorCredencial revocador) {
        this.bd = bd;
        this.proveedor = proveedor;
        this.revocador = revocador;
    }

    /** @return la credencial, con el identificador que hay que usar para devolverla en lugar del lease de OpenBao */
    public CredencialEfimera entregar(String spiffeId, String empresa, String fuente, String perfil) {
        String recurso = empresa + "/" + fuente + "/" + perfil;
        String id = UUID.randomUUID().toString();
        Object r = bd.enTx(tx -> {
            tx.uno("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", f -> 0, "go-credencial/" + empresa + "/" + fuente); // cuenta y reserva a la vez
            var p = tx.uno("SELECT g.name, g.expires_at, p.id, f.motor, f.host, f.puerto, f.base_datos, p.modo_identidad, p.secreto_ref, f.limite_conexiones"
                            + VIGENTE + " JOIN go_fuente f ON f.empresa = b.tenant AND f.fuente = b.data_source"
                            + " WHERE i.spiffe_id = ? AND i.active AND g.tenant = ? AND b.data_source = ? AND g.access_profile = ?"
                            + " ORDER BY g.expires_at DESC, g.name LIMIT 1",
                    f -> new Permitida(f.getString(1), f.getTimestamp(2).toInstant(), new Descriptor(f.getString(3), empresa, perfil, f.getString(4),
                            f.getString(5), f.getInt(6), f.getString(7), f.getString(8), f.getString(9), fuente), f.getObject(10) == null ? null : f.getLong(10)),
                    spiffeId, empresa, fuente, perfil).orElse(null);
            String no = p == null ? "sin concesión vigente" : p.limite != null && p.limite <= tx.uno("SELECT count(*) FROM go_runtime.issued_credential"
                    + " WHERE tenant = ? AND data_source = ? AND returned_at IS NULL AND expires_at > now()", f -> f.getLong(1), empresa, fuente).orElseThrow()
                    ? "límite de " + p.limite + " conexiones" : null;
            if (no != null) {
                tx.auditar(spiffeId, "CREDENTIAL", recurso, "denied", no);
                return p == null ? new AccesoDenegadoException("sin concesión vigente") : new SinLugarException(empresa + "/" + fuente);
            }
            tx.ejecutar("INSERT INTO go_runtime.issued_credential (credential, spiffe_id, grant_name, tenant, data_source, access_profile, expires_at)"
                    + " VALUES (?::uuid, ?, ?, ?, ?, ?, ?)", id, spiffeId, p.concesion, empresa, fuente, perfil, Instant.now().plus(RESERVA));
            return p;
        });
        if (r instanceof RuntimeException e) {
            throw e; // después de confirmar: el rechazo queda en la auditoría
        }
        Permitida p = (Permitida) r;
        CredencialEfimera c;
        try {
            c = proveedor.obtener(p.descriptor);
        } catch (RuntimeException e) {
            devuelta(id);
            throw e;
        }
        Instant expira = c.expiraEn().isBefore(p.concesionExpira) ? c.expiraEn() : p.concesionExpira;
        try {
            bd.enTx(tx -> {
                tx.auditar(spiffeId, "CREDENTIAL", recurso, "ok", p.concesion + " usuario " + c.usuario());
                return tx.ejecutar("UPDATE go_runtime.issued_credential SET lease = ?, db_username = ?, expires_at = ? WHERE credential = ?::uuid",
                        c.leaseId(), c.usuario(), expira, id);
            });
        } catch (RuntimeException e) {
            revocador.revocar(c.leaseId()); // sin registro no se podría retirar
            throw e;
        }
        return new CredencialEfimera(c.usuario(), c.secreto(), id, expira);
    }

    /** La aplicación cerró la conexión. Solo puede devolver las suyas; repetirlo no hace nada. */
    public void devolver(String spiffeId, String id) {
        String uuid = UUID.fromString(id).toString();
        bd.enTx(tx -> tx.uno("SELECT lease FROM go_runtime.issued_credential WHERE credential = ?::uuid AND spiffe_id = ? AND returned_at IS NULL",
                f -> new Entregada(uuid, f.getString(1)), uuid, spiffeId)).ifPresent(this::retirar);
    }

    /**
     * Retira las credenciales de quien perdió su concesión: OpenBao borra el usuario de BD, <b>aunque la aplicación no use
     * el SDK</b>. Se ejecuta cada pocos segundos; varias instancias pueden hacerlo a la vez.
     */
    public int retirarSinConcesion() {
        List<Entregada> l = bd.enTx(tx -> tx.lista("SELECT c.credential, c.lease FROM go_runtime.issued_credential c"
                + " WHERE c.returned_at IS NULL AND c.lease IS NOT NULL AND NOT (c.expires_at > now() AND EXISTS (SELECT 1" + VIGENTE
                + " WHERE i.spiffe_id = c.spiffe_id AND i.active AND g.tenant = c.tenant AND b.data_source = c.data_source"
                + " AND g.access_profile = c.access_profile))", f -> new Entregada(f.getString(1), f.getString(2))));
        RuntimeException fallo = null;
        int n = 0;
        for (Entregada e : l) {
            try {
                retirar(e);
                n++;
            } catch (RuntimeException x) { // las demás no esperan; esta se reintenta en la próxima pasada
                fallo = x;
            }
        }
        if (fallo != null) {
            throw fallo;
        }
        return n;
    }

    private void retirar(Entregada e) {
        if (e.lease != null) {
            revocador.revocar(e.lease); // primero en OpenBao: el lugar se libera cuando el usuario ya no existe
        }
        devuelta(e.id);
    }

    private void devuelta(String id) {
        bd.enTx(tx -> tx.ejecutar("UPDATE go_runtime.issued_credential SET returned_at = now() WHERE credential = ?::uuid AND returned_at IS NULL", id));
    }
}
