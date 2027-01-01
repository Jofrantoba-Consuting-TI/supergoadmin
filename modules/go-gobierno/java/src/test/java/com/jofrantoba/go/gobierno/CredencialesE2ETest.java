package com.jofrantoba.go.gobierno;

import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.ProveedorCredencial;
import com.jofrantoba.go.contracts.puerto.RevocadorCredencial;
import com.jofrantoba.go.cp.proceso.AccesoDenegadoException;
import com.jofrantoba.go.gobierno.proceso.ProcesoConcesiones;
import com.jofrantoba.go.gobierno.proceso.ProcesoConcesiones.Decision;
import com.jofrantoba.go.gobierno.proceso.ProcesoCredenciales;
import com.jofrantoba.go.gobierno.proceso.ProcesoCredenciales.SinLugarException;
import com.jofrantoba.go.gobierno.proceso.ProcesoDefiniciones;
import com.jofrantoba.go.gobierno.repositorio.Bd;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P0-06A: la emisión de credenciales es durable y no libera el cupo por reloj. Con un proveedor/revocador falsos (sin
 * OpenBao) se inyectan fallos en cada transición y se comprueba que no hay sobreasignación ni credenciales huérfanas.
 */
class CredencialesE2ETest {

    private static final String RW = "read-write";
    private static Lab lab;
    private static int n;

    private Bd bd;
    private String base;
    private ProcesoConcesiones concesiones;
    private Concesion vig;

    /** Un tuple con concesión vigente, descubierto por consulta tras sembrar. */
    private record Concesion(String spiffe, String tenant, String fuente, String perfil, String grant) {
    }

    @BeforeAll
    static void arriba() throws Exception {
        lab = new Lab();
    }

    @AfterAll
    static void abajo() {
        lab.close();
    }

    @BeforeEach
    void sembrar() throws Exception {
        base = "cred" + ++n;
        bd = lab.gobierno(base);
        var yaml = new ProcesoDefiniciones(bd);
        concesiones = new ProcesoConcesiones(bd);
        importar(yaml, Lab.ejemplo());
        importar(yaml, Files.readString(Path.of("../ejemplos/reportes.yaml")));
        concesiones.aprobarPolitica(Lab.APROBADOR, "operaciones", RW, 1, "revisada");
        concesiones.aprobarPolitica(Lab.APROBADOR, "reportes", "read-only", 1, "revisada");
        for (String g : List.of("grant-001", "grant-002", "grant-003")) {
            concesiones.decidir(Lab.APROBADOR, g, Decision.APPROVE, "necesaria");
        }
        vig = unaVigente();
        limite(vig, 1); // una sola conexión: hace visible cualquier sobreasignación
    }

    private void importar(ProcesoDefiniciones yaml, String y) {
        yaml.importar(Lab.ADMIN, y.replace("host: db-prod", "host: 127.0.0.1").replace("port: 5432", "port: " + lab.pg.getMappedPort(5432)), false);
    }

    /** Descubre, sin depender del detalle del YAML, una identidad con concesión activa y su destino. */
    private Concesion unaVigente() throws Exception {
        try (Connection c = lab.admin(base); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT i.spiffe_id, g.tenant, b.data_source, g.access_profile, g.name"
                     + " FROM go_governance.service_grant g"
                     + " JOIN go_registry.workload_identity i ON i.application = g.application AND i.workload = g.workload"
                     + "   AND i.environment = g.environment AND i.active AND g.approved_at >= i.registered_at"
                     + " JOIN go_catalog.effective_binding b ON b.tenant = g.tenant AND b.environment = g.environment"
                     + "   AND b.database_service = g.database_service AND b.access_profile = g.access_profile AND b.target = g.approved_target"
                     + " WHERE g.state = 'active' AND g.valid_from <= now() AND g.expires_at > now()"
                     + " ORDER BY g.name LIMIT 1")) {
            assertTrue(r.next(), "el sembrado debe dejar al menos una concesión vigente");
            return new Concesion(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getString(5));
        }
    }

    private void limite(Concesion v, int lim) throws Exception {
        try (Connection c = lab.admin(base); Statement s = c.createStatement()) {
            s.executeUpdate("UPDATE go_fuente SET limite_conexiones = " + lim + " WHERE empresa = '" + v.tenant + "' AND fuente = '" + v.fuente + "'");
        }
    }

    private long vivas() throws Exception {
        try (Connection c = lab.admin(base); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT count(*) FROM go_runtime.issued_credential WHERE returned_at IS NULL")) {
            r.next();
            return r.getLong(1);
        }
    }

    private String estado() throws Exception {
        try (Connection c = lab.admin(base); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT string_agg(state, ',' ORDER BY issued_at) FROM go_runtime.issued_credential WHERE returned_at IS NULL")) {
            r.next();
            return r.getString(1);
        }
    }

    private CredencialEfimera cred(String lease) {
        return new CredencialEfimera("db_user", "secreto".toCharArray(), lease, Instant.now().plusSeconds(3600));
    }

    // -----------------------------------------------------------------------------------------------------------------

    @Test
    void un_fallo_ambiguo_del_proveedor_no_libera_el_lugar() throws Exception {
        var revocados = new CopyOnWriteArrayList<String>();
        ProveedorCredencial falla = d -> { throw new RuntimeException("timeout del proveedor"); };
        ProveedorCredencial ok = d -> cred("lease-2");
        var p1 = new ProcesoCredenciales(bd, falla, revocados::add);

        // El proveedor falla de forma ambigua: pudo crear el usuario. La reserva queda 'uncertain', sin soltar el cupo.
        assertThrows(RuntimeException.class, () -> p1.entregar(vig.spiffe, vig.tenant, vig.fuente, vig.perfil));
        assertEquals(1, vivas(), "la reserva incierta debe seguir ocupando el lugar");
        assertEquals("uncertain", estado());

        // Con el límite en 1 y la reserva aún viva, una segunda entrega NO debe sobreasignar.
        var p2 = new ProcesoCredenciales(bd, ok, revocados::add);
        assertThrows(SinLugarException.class, () -> p2.entregar(vig.spiffe, vig.tenant, vig.fuente, vig.perfil));
        assertEquals(1, vivas());
    }

    @Test
    void revocacion_concurrente_durante_la_emision_no_activa_la_credencial() throws Exception {
        var revocados = new CopyOnWriteArrayList<String>();
        // El proveedor tarda: entre reservar y activar, la concesión se revoca (ventana de revocación concurrente).
        ProveedorCredencial tardio = d -> {
            concesiones.decidir(Lab.ADMIN, vig.grant, Decision.REVOKE, "incidente durante la emisión");
            return cred("lease-rev");
        };
        var p = new ProcesoCredenciales(bd, tardio, revocados::add);

        assertThrows(AccesoDenegadoException.class, () -> p.entregar(vig.spiffe, vig.tenant, vig.fuente, vig.perfil));
        assertTrue(revocados.contains("lease-rev"), "la credencial emitida en la ventana debe revocarse, no quedar huérfana");
        assertEquals(0, vivas(), "la fila debe quedar devuelta: no se activó");
    }

    @Test
    void una_reserva_huerfana_se_reconcilia_por_horizonte_no_por_reloj_corto() throws Exception {
        var revocados = new CopyOnWriteArrayList<String>();
        ProveedorCredencial falla = d -> { throw new RuntimeException("caída entre reservar y confirmar"); };
        // Horizonte muy corto SOLO para la prueba: pasado él, el proveedor ya habría removido cualquier usuario.
        var p = new ProcesoCredenciales(bd, falla, revocados::add, Duration.ofMillis(300));

        assertThrows(RuntimeException.class, () -> p.entregar(vig.spiffe, vig.tenant, vig.fuente, vig.perfil));
        assertEquals(1, vivas());
        // Antes del horizonte: la reconciliación NO libera el lugar (podría haber una emisión en vuelo).
        p.retirarSinConcesion();
        assertEquals(1, vivas(), "no se libera por reloj antes del horizonte");
        // Pasado el horizonte: recién ahí se reconcilia y se libera.
        Thread.sleep(400);
        p.retirarSinConcesion();
        assertEquals(0, vivas(), "pasado el horizonte la reserva huérfana se reconcilia");
    }

    @Test
    void entrega_devolucion_feliz_ocupa_y_libera_un_lugar() throws Exception {
        var revocados = new CopyOnWriteArrayList<String>();
        var p = new ProcesoCredenciales(bd, d -> cred("lease-1"), revocados::add);

        CredencialEfimera c = p.entregar(vig.spiffe, vig.tenant, vig.fuente, vig.perfil);
        assertEquals(1, vivas());
        assertEquals("active", estado());

        p.devolver(vig.spiffe, c.leaseId());
        assertEquals(0, vivas(), "al devolver se libera el lugar");
        assertTrue(revocados.contains("lease-1"), "al devolver se revoca el lease en el proveedor");
    }
}
