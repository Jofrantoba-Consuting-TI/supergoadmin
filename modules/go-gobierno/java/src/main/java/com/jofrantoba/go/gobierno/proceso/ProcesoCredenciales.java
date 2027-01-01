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
 * <p>Cada credencial ocupa un lugar en el límite de la base ({@code go_fuente.limite_conexiones}) hasta que se <b>devuelve,
 * se retira o se reconcilia</b>. Si el rol de BD se crea con {@code CONNECTION LIMIT 1}, ese límite lo hace cumplir el motor.
 *
 * <p><b>P0-06A.</b> La emisión es una máquina de estados durable ({@code issued_credential.state}): el lugar se cuenta
 * mientras {@code returned_at IS NULL} y <b>nunca se libera por reloj</b>. Si el proceso muere entre reservar y confirmar,
 * o el proveedor falla de forma ambigua, el lugar queda retenido (estados {@code reserved}/{@code uncertain}) y lo resuelve
 * la reconciliación, no un vencimiento arbitrario. La credencial se ata a {@code (grant_name, policy_version)} y se
 * <b>revalida la concesión antes de activarla</b>, para cerrar la ventana de revocación concurrente a la emisión.
 */
public final class ProcesoCredenciales {

    /**
     * Horizonte de reconciliación por defecto de una reserva no confirmada. Debe ser <b>mayor o igual</b> que el TTL
     * máximo de las credenciales dinámicas del proveedor: pasado ese lapso desde {@code issued_at}, el proveedor ya
     * removió cualquier usuario que hubiera creado, y el lugar de una reserva huérfana se puede liberar con certeza.
     */
    private static final Duration HORIZONTE = Duration.ofHours(1);

    /** La base ya entregó todas las conexiones que admite. */
    public static final class SinLugarException extends RuntimeException {
        SinLugarException(String donde) {
            super("la base " + donde + " llegó a su límite de conexiones");
        }
    }

    private static final String VIGENTE = ProcesoAutorizar.CONCESION_VIGENTE
            + " JOIN go_definicion_pool p ON p.empresa = b.tenant AND p.fuente = b.data_source AND p.rol = b.access_profile";

    private record Permitida(String concesion, int politica, Instant concesionExpira, Descriptor descriptor, Long limite) {
    }

    /** Una fila de issued_credential que la reconciliación debe resolver. */
    private record Pendiente(String id, String estado, String lease, boolean vencida, boolean vigente) {
    }

    private final Bd bd;
    private final ProveedorCredencial proveedor;
    private final RevocadorCredencial revocador;
    private final Duration horizonte;

    public ProcesoCredenciales(Bd bd, ProveedorCredencial proveedor, RevocadorCredencial revocador) {
        this(bd, proveedor, revocador, HORIZONTE);
    }

    /** @param horizonte lapso tras el cual una reserva/incierta sin lease se puede liberar (>= TTL máx. del proveedor) */
    public ProcesoCredenciales(Bd bd, ProveedorCredencial proveedor, RevocadorCredencial revocador, Duration horizonte) {
        this.bd = bd;
        this.proveedor = proveedor;
        this.revocador = revocador;
        this.horizonte = horizonte;
    }

    /** @return la credencial, con el identificador que hay que usar para devolverla en lugar del lease de OpenBao */
    public CredencialEfimera entregar(String spiffeId, String empresa, String fuente, String perfil) {
        String recurso = empresa + "/" + fuente + "/" + perfil;
        String id = UUID.randomUUID().toString();
        Instant horizonteReserva = Instant.now().plus(horizonte);
        Object r = bd.enTx(tx -> {
            tx.uno("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", f -> 0, "go-credencial/" + empresa + "/" + fuente); // cuenta y reserva a la vez
            var p = tx.uno("SELECT g.name, g.policy_version, g.expires_at, p.id, f.motor, f.host, f.puerto, f.base_datos, p.modo_identidad, p.secreto_ref, f.limite_conexiones"
                            + VIGENTE + " JOIN go_fuente f ON f.empresa = b.tenant AND f.fuente = b.data_source"
                            + " WHERE i.spiffe_id = ? AND i.active AND g.tenant = ? AND b.data_source = ? AND g.access_profile = ?"
                            + " ORDER BY g.expires_at DESC, g.name LIMIT 1",
                    f -> new Permitida(f.getString(1), f.getInt(2), f.getTimestamp(3).toInstant(), new Descriptor(f.getString(4), empresa, perfil, f.getString(5),
                            f.getString(6), f.getInt(7), f.getString(8), f.getString(9), f.getString(10), fuente), f.getObject(11) == null ? null : f.getLong(11)),
                    spiffeId, empresa, fuente, perfil).orElse(null);
            // El lugar se cuenta mientras no se haya devuelto; NO se descuenta por vencimiento (una reserva viva nunca subcuenta).
            String no = p == null ? "sin concesión vigente" : p.limite != null && p.limite <= tx.uno("SELECT count(*) FROM go_runtime.issued_credential"
                    + " WHERE tenant = ? AND data_source = ? AND returned_at IS NULL", f -> f.getLong(1), empresa, fuente).orElseThrow()
                    ? "límite de " + p.limite + " conexiones" : null;
            if (no != null) {
                tx.auditar(spiffeId, "CREDENTIAL", recurso, "denied", no);
                return p == null ? new AccesoDenegadoException("sin concesión vigente") : new SinLugarException(empresa + "/" + fuente);
            }
            tx.ejecutar("INSERT INTO go_runtime.issued_credential (credential, spiffe_id, grant_name, policy_version, tenant, data_source, access_profile, state, expires_at)"
                    + " VALUES (?::uuid, ?, ?, ?, ?, ?, ?, 'reserved', ?)", id, spiffeId, p.concesion, p.politica, empresa, fuente, perfil, horizonteReserva);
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
            marcarIncierta(id); // el proveedor pudo haber creado el usuario: NO se libera el lugar, se reconciliará
            throw e;
        }
        Instant expira = c.expiraEn().isBefore(p.concesionExpira) ? c.expiraEn() : p.concesionExpira;
        boolean activada;
        try {
            activada = bd.enTx(tx -> {
                // Revalidar ANTES de activar: cierra la ventana de revocación concurrente a la emisión. Atada a la misma
                // concesión y versión de política con que se reservó; el JOIN de binding revalida además el destino aprobado.
                boolean vigente = tx.uno("SELECT 1" + VIGENTE
                        + " WHERE i.spiffe_id = ? AND i.active AND g.tenant = ? AND b.data_source = ? AND g.access_profile = ?"
                        + " AND g.name = ? AND g.policy_version = ? LIMIT 1", f -> 1, spiffeId, empresa, fuente, perfil, p.concesion, p.politica).isPresent();
                if (!vigente) {
                    tx.auditar(spiffeId, "CREDENTIAL", recurso, "denied", "la concesión dejó de valer durante la emisión");
                    tx.ejecutar("UPDATE go_runtime.issued_credential SET state = 'returned', returned_at = now()"
                            + " WHERE credential = ?::uuid AND returned_at IS NULL", id);
                    return false;
                }
                tx.auditar(spiffeId, "CREDENTIAL", recurso, "ok", p.concesion + " usuario " + c.usuario());
                tx.ejecutar("UPDATE go_runtime.issued_credential SET state = 'active', lease = ?, db_username = ?, expires_at = ? WHERE credential = ?::uuid",
                        c.leaseId(), c.usuario(), expira, id);
                return true;
            });
        } catch (RuntimeException e) {
            revocador.revocar(c.leaseId()); // el lease sigue en memoria: se puede retirar sin dejar huérfana
            c.limpiar();
            throw e;
        }
        if (!activada) {
            revocador.revocar(c.leaseId());
            c.limpiar();
            throw new AccesoDenegadoException("la concesión dejó de valer durante la emisión");
        }
        return new CredencialEfimera(c.usuario(), c.secreto(), id, expira);
    }

    /** La aplicación cerró la conexión. Solo puede devolver las suyas; repetirlo no hace nada. */
    public void devolver(String spiffeId, String id) {
        String uuid = UUID.fromString(id).toString();
        bd.enTx(tx -> tx.uno("SELECT state, lease FROM go_runtime.issued_credential WHERE credential = ?::uuid AND spiffe_id = ? AND returned_at IS NULL",
                f -> new Pendiente(uuid, f.getString(1), f.getString(2), false, false), uuid, spiffeId)).ifPresent(this::resolver);
    }

    /**
     * Retira las credenciales de quien perdió su concesión y <b>reconcilia</b> las reservas huérfanas: OpenBao borra el
     * usuario de BD, <b>aunque la aplicación no use el SDK</b>. Se ejecuta cada pocos segundos; varias instancias pueden
     * hacerlo a la vez. No libera ningún lugar por reloj: solo cuando el destino confirma que la sesión ya no existe.
     */
    public int retirarSinConcesion() {
        List<Pendiente> l = bd.enTx(tx -> tx.lista("SELECT c.credential, c.state, c.lease, (c.expires_at <= now()) AS vencida,"
                + " EXISTS (SELECT 1" + VIGENTE + " WHERE i.spiffe_id = c.spiffe_id AND i.active AND g.tenant = c.tenant"
                + " AND b.data_source = c.data_source AND g.access_profile = c.access_profile"
                + " AND g.name = c.grant_name AND g.policy_version = c.policy_version) AS vigente"
                + " FROM go_runtime.issued_credential c WHERE c.returned_at IS NULL",
                f -> new Pendiente(f.getString(1), f.getString(2), f.getString(3), f.getBoolean(4), f.getBoolean(5))));
        RuntimeException fallo = null;
        int n = 0;
        for (Pendiente e : l) {
            try {
                if (decidirRetiro(e)) {
                    resolver(e);
                    n++;
                }
            } catch (RuntimeException x) { // las demás no esperan; esta se reintenta en la próxima pasada
                fallo = x;
            }
        }
        if (fallo != null) {
            throw fallo;
        }
        return n;
    }

    /** ¿Esta fila pendiente debe retirarse/reconciliarse ahora? Nunca por mero vencimiento de una credencial viva. */
    private boolean decidirRetiro(Pendiente e) {
        return switch (e.estado) {
            // activa: se retira si su concesión dejó de valer, o si la credencial ya venció de verdad.
            case "active" -> !e.vigente || e.vencida;
            // incierta: con lease se revoca ya; sin lease, solo pasado el horizonte (el proveedor ya la removió).
            case "uncertain" -> e.lease != null || e.vencida;
            // reservada (emisión en vuelo o abortada): solo pasado el horizonte; antes, se respeta la emisión en curso.
            case "reserved" -> e.vencida;
            default -> false;
        };
    }

    private void resolver(Pendiente e) {
        if (e.lease != null) {
            revocador.revocar(e.lease); // primero en OpenBao: el lugar se libera cuando el usuario ya no existe
        }
        bd.enTx(tx -> tx.ejecutar("UPDATE go_runtime.issued_credential SET state = 'returned', returned_at = now()"
                + " WHERE credential = ?::uuid AND returned_at IS NULL", e.id));
    }

    private void marcarIncierta(String id) {
        bd.enTx(tx -> tx.ejecutar("UPDATE go_runtime.issued_credential SET state = 'uncertain'"
                + " WHERE credential = ?::uuid AND returned_at IS NULL AND state = 'reserved'", id));
    }
}
