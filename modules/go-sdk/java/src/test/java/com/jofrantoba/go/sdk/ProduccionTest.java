package com.jofrantoba.go.sdk;

import com.jofrantoba.go.adaptador.cupo.ControlCuposValkey;
import com.jofrantoba.go.adaptador.cupo.LimitesDefinidos;
import com.jofrantoba.go.adaptador.cupo.OpcionesCupo;
import com.jofrantoba.go.adaptador.jdbc.FuenteDatosMultiTenantHikari;
import com.jofrantoba.go.adaptador.rotacion.OpcionesRotacion;
import com.jofrantoba.go.adaptador.transporte.ModoTransporte;
import com.jofrantoba.go.adaptador.valkey.ListaRevocacionValkey;
import com.jofrantoba.go.adaptador.valkey.RegistroConcesionValkey;
import com.jofrantoba.go.adaptador.valkey.RegistroGeneracionValkey;
import com.jofrantoba.go.contracts.dto.Autorizacion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.dto.IdentidadVerificada;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
import com.jofrantoba.go.cp.adaptador.PublicadorAuditoriaEnMemoria;
import com.jofrantoba.go.cp.adaptador.RegistroConcesionCifradoEnMemoria;
import com.jofrantoba.go.cp.proceso.ProcesoAuditoria;
import com.jofrantoba.go.cp.proceso.ProcesoConcesion;
import com.jofrantoba.go.cp.proceso.RevocarAcceso;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import redis.clients.jedis.JedisPooled;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Auditoría P0-02 y P0-03: en producción no se arranca con una protección apagada. Paridad con ProduccionE2E de .NET. */
class ProduccionTest {

    private static final byte[] K = "clave-lab-32-bytes-xxxxxxxxxxxxx".getBytes(StandardCharsets.UTF_8);

    private static FuenteDatosMultiTenantHikari fuente(ModoTransporte modo, OpcionesRotacion rotacion, OpcionesCupo cupo) {
        return new FuenteDatosMultiTenantHikari(
                (e, r) -> Optional.of(new Descriptor("d", e, r, "POSTGRESQL", "127.0.0.1", 1, "bd", "SET_ROLE", "x")),
                d -> new CredencialEfimera("app", "app".toCharArray(), "", Instant.now().plusSeconds(3600)),
                new PropagadorIdentidadPostgres(), 2, modo, null, rotacion, cupo);
    }

    @Test
    void sin_protecciones_dice_todo_lo_que_falta() {
        try (var f = fuente(ModoTransporte.PLANO, null, null)) {
            var e = assertThrows(IllegalStateException.class, () -> ClienteGo.builder().fuente(f)
                    .concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K)))
                    .auditoria(new ProcesoAuditoria(new PublicadorAuditoriaEnMemoria(), K)).construirParaProduccion());
            System.out.println("[GO-PRODUCCION] " + e.getMessage());
            assertEquals(9, e.getMessage().lines().filter(l -> l.startsWith("- ")).count(), e.getMessage());
        }
    }

    @Test
    void el_token_fijo_de_openbao_no_se_admite() {
        var fijo = new com.jofrantoba.go.adaptador.openbao.ProveedorCredencialOpenBao("https://openbao:8200", "token");
        try (var f = new FuenteDatosMultiTenantHikari((e, r) -> Optional.empty(), fijo, new PropagadorIdentidadPostgres(), 2);
             ClienteGo pruebas = ClienteGo.builder().fuente(f).concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K))).construir()) {
            var e = assertThrows(IllegalStateException.class, () -> ClienteGo.builder().fuente(f)
                    .concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K))).construirParaProduccion());
            assertTrue(e.getMessage().contains("OpenBao con token fijo"), e.getMessage());
        }
    }

    @Test
    void con_todo_arranca_pero_no_abre_una_base_sin_cifrar() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        try (var valkey = new GenericContainer<>("valkey/valkey:8.1-alpine").withExposedPorts(6379)) {
            valkey.start();
            try (var jedis = new JedisPooled(valkey.getHost(), valkey.getMappedPort(6379))) {
                var fijo = new ControlCuposValkey(jedis, 5, "go:");
                assertEquals(3, fijo.problemasProduccion().size(), "" + fijo.problemasProduccion());
                valkey.execInContainer("valkey-cli", "config", "set", "appendonly", "yes");
                valkey.execInContainer("valkey-cli", "config", "set", "maxmemory-policy", "allkeys-lru");
                var cupo = new ControlCuposValkey(jedis, new LimitesDefinidos(null), "go:").reteniendoInciertos();
                assertEquals(1, cupo.problemasProduccion().size(), "" + cupo.problemasProduccion());
                valkey.execInContainer("valkey-cli", "config", "set", "maxmemory-policy", "noeviction");

                var revocaciones = new ListaRevocacionValkey(jedis, "go:");
                var rotacion = OpcionesRotacion.porDefecto(new RegistroGeneracionValkey(jedis, "go:"), lease -> { }, "rep");
                try (var f = fuente(ModoTransporte.PLANO, rotacion, OpcionesCupo.porDefecto(cupo));
                     ClienteGo go = ClienteGo.builder().fuente(f)
                             .concesiones(new ProcesoConcesion(new RegistroConcesionValkey(jedis, K, K, "go:"), revocaciones))
                             .auditoria(new ProcesoAuditoria(e -> { }, K)).revocador(new RevocarAcceso(revocaciones))
                             .gobierno(l -> l.stream().map(a -> Optional.of(new Autorizacion("g", "app/api", "prod", a.servicio(), Set.of(), 1,
                                     Instant.now().plusSeconds(3600), Duration.ofMinutes(1)))).toList())
                             .verificador(t -> new IdentidadVerificada("ana", "e", Set.of("lectura"), Instant.now(), Instant.now().plusSeconds(60)))
                             .construirParaProduccion()) {
                    assertThrows(IllegalStateException.class, () -> go.abrirSesion("e", "lectura", "ana", Duration.ofMinutes(1)));
                    var e = assertThrows(IllegalStateException.class, () -> go.abrirSesionConToken("t", "lectura", Duration.ofMinutes(1)));
                    assertTrue(e.getMessage().contains("sin TLS"), e.getMessage());
                }
            }
        }
    }
}
