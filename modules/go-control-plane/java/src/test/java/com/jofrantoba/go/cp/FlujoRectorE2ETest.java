package com.jofrantoba.go.cp;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.FuenteDatosMultiTenant;
import com.jofrantoba.go.cp.adaptador.FuenteDatosMultiTenantJdbc;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
import com.jofrantoba.go.cp.adaptador.PublicadorAuditoriaEnMemoria;
import com.jofrantoba.go.cp.adaptador.RegistroConcesionCifradoEnMemoria;
import com.jofrantoba.go.cp.proceso.ResultadoEmision;
import com.jofrantoba.go.cp.proceso.ProcesoAuditoria;
import com.jofrantoba.go.cp.proceso.ProcesoConcesion;
import com.jofrantoba.go.cp.proceso.ProcesoDatasource;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tracer bullet de INC-01: cose el flujo rector de extremo a extremo (S1→S4) con
 * adaptores dobles, sin infraestructura. Prueba que la costura MPC-Limpio funciona
 * entera y que <b>el secreto nunca sale de Process</b> ni la app maneja credenciales.
 */
class FlujoRectorE2ETest {

    private static final byte[] K_INDEX = "indice-lab-32-bytes-xxxxxxxxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final byte[] K_SEAL = "sello-lab-32-bytes-aes256-xxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final byte[] K_AUDIT = "clave-cadena-lab-32-bytes-xxxxxx".getBytes(StandardCharsets.UTF_8);

    @Test
    void flujo_rector_extremo_a_extremo() {
        // --- Cableado (composición raíz) ---
        var registro = new RegistroConcesionCifradoEnMemoria(K_INDEX, K_SEAL);
        var concesiones = new ProcesoConcesion(registro);

        Descriptor d = new Descriptor("desc-1", "empresa-a", "lectura", "POSTGRESQL",
                "pg-host", 5432, "appdb", "SET_ROLE", "openbao:database/creds/rol-empresa-a");
        var datasource = new ProcesoDatasource(
                (e, r) -> Optional.of(d),
                desc -> new CredencialEfimera("v-token-din", "efimera123".toCharArray(),
                        "lease-1", Instant.now().plusSeconds(900)));
        var cap = new ConexionCaptura();
        FuenteDatosMultiTenant fuente = new FuenteDatosMultiTenantJdbc(
                datasource, (url, user, secreto) -> cap.conexion(), new PropagadorIdentidadPostgres());

        var pubAuditoria = new PublicadorAuditoriaEnMemoria();
        var auditoria = new ProcesoAuditoria(pubAuditoria, K_AUDIT);

        // --- S1: la app obtiene una concesión (token opaco) ---
        ResultadoEmision emision = concesiones.emitir("empresa-a", "lectura", "ana@empresa-a",
                Duration.ofMinutes(15));
        String token = emision.tokenOpaco();
        assertNotNull(token);

        // --- La app presenta SOLO el token; GO resuelve la concesión ---
        Concesion c = concesiones.resolver(token).orElseThrow();
        assertEquals("ana@empresa-a", c.usuarioFinal());

        // --- S2+S3: conexión sin credenciales de la app, con identidad propagada ---
        Connection conn = fuente.getConnection(c);
        assertNotNull(conn);
        // identidad del usuario final propagada para RLS (parametrizada):
        assertTrue(cap.ejecutados.stream().anyMatch(s -> s.contains("set_config")));
        assertEquals("ana@empresa-a", cap.parametros.get(2));

        // --- S4: auditoría atribuida y encadenada ---
        auditoria.registrar(c.empresa(), c.usuarioFinal(), "GET_CONNECTION", "appdb");
        auditoria.registrar(c.empresa(), c.usuarioFinal(), "SELECT", "t_demo");
        assertEquals("ana@empresa-a", pubAuditoria.eventos().get(0).usuarioFinal());
        assertTrue(ProcesoAuditoria.verificarCadena(K_AUDIT, pubAuditoria.eventos()));

        // --- Invariantes de seguridad del flujo ---
        // la app nunca aportó usuario/clave; el token no es la llave ni va en claro:
        assertFalse(registro.algunBlobContieneTexto("ana@empresa-a"));
        assertFalse(registro.algunBlobContieneTexto(token));
    }
}
