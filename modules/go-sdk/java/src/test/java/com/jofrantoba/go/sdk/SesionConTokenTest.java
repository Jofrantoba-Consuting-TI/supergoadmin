package com.jofrantoba.go.sdk;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.IdentidadVerificada;
import com.jofrantoba.go.contracts.puerto.VerificadorIdentidad;
import com.jofrantoba.go.contracts.puerto.VerificadorIdentidad.IdentidadRechazadaException;
import com.jofrantoba.go.cp.adaptador.ListaRevocacionEnMemoria;
import com.jofrantoba.go.cp.adaptador.PublicadorAuditoriaEnMemoria;
import com.jofrantoba.go.cp.adaptador.RegistroConcesionCifradoEnMemoria;
import com.jofrantoba.go.cp.proceso.AccesoDenegadoException;
import com.jofrantoba.go.cp.proceso.ProcesoAuditoria;
import com.jofrantoba.go.cp.proceso.ProcesoConcesion;
import com.jofrantoba.go.cp.proceso.RevocarAcceso;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Sesiones abiertas con el token del IdP: quién es y de qué empresa lo dice el token, no la app. */
class SesionConTokenTest {

    private static final Duration TTL = Duration.ofMinutes(15);
    private static final byte[] K = "clave-lab-de-32-bytes-xxxxxxxxxx".getBytes(StandardCharsets.UTF_8);

    private final List<Concesion> abiertas = new ArrayList<>();
    private final PublicadorAuditoriaEnMemoria eventos = new PublicadorAuditoriaEnMemoria();
    private int verificaciones;
    private Set<String> roles = Set.of("lectura");
    private Instant emitida = Instant.now().minusSeconds(10);
    private Instant expira = Instant.now().plusSeconds(3600);

    private ClienteGo cliente(boolean conVerificador) {
        ListaRevocacionEnMemoria revocaciones = new ListaRevocacionEnMemoria();
        VerificadorIdentidad verificador = token -> {
            verificaciones++;
            if (!token.equals("bueno")) {
                throw new IdentidadRechazadaException("token de identidad rechazado", null);
            }
            return new IdentidadVerificada("ana", "empresa-a", roles, emitida, expira);
        };
        ClienteGo.Builder b = ClienteGo.builder()
                .concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K), revocaciones))
                .fuente(c -> {
                    abiertas.add(c);
                    return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                            new Class[]{Connection.class}, (p, m, a) -> m.getReturnType() == boolean.class ? true : null);
                })
                .auditoria(new ProcesoAuditoria(eventos, K))
                .revocador(new RevocarAcceso(revocaciones));
        return (conVerificador ? b.verificador(verificador) : b).construir();
    }

    @Test
    void empresa_y_usuario_salen_del_token() {
        try (SesionGo s = cliente(true).abrirSesionConToken("bueno", "lectura", TTL)) {
            assertEquals("empresa-a", s.concesion().empresa());
            assertEquals("ana", s.concesion().usuarioFinal());
        }
    }

    @Test
    void sin_token_valido_o_sin_el_rol_no_se_abre_conexion() {
        ClienteGo go = cliente(true);
        assertThrows(IdentidadRechazadaException.class, () -> go.abrirSesionConToken("malo", "lectura", TTL));
        assertThrows(AccesoDenegadoException.class, () -> go.abrirSesionConToken("bueno", "admin", TTL));
        assertTrue(abiertas.isEmpty());
        assertEquals("SESION_DENEGADA", eventos.eventos().getLast().accion());
    }

    @Test
    void con_verificador_no_se_acepta_la_identidad_como_texto() {
        ClienteGo go = cliente(true);
        assertThrows(IllegalStateException.class, () -> go.abrirSesion("empresa-b", "lectura", "ana", TTL));
        assertThrows(IllegalStateException.class,
                () -> go.enTransaccion("empresa-b", "lectura", "ana", TTL, (s, cx) -> 1));
        assertThrows(IllegalStateException.class, () -> cliente(false).abrirSesionConToken("bueno", "lectura", TTL));
        assertTrue(abiertas.isEmpty());
    }

    @Test
    void la_concesion_no_dura_mas_que_el_token() {
        expira = Instant.now().plusSeconds(60);
        try (SesionGo s = cliente(true).abrirSesionConToken("bueno", "lectura", TTL)) {
            assertFalse(s.concesion().expiraEn().isAfter(expira.plusSeconds(1)));
        }
        expira = Instant.now().minusSeconds(1);
        assertThrows(IdentidadRechazadaException.class,
                () -> cliente(true).abrirSesionConToken("bueno", "lectura", TTL));
    }

    @Test
    void revocado_el_usuario_su_token_anterior_no_sirve_y_uno_nuevo_si() {
        ClienteGo go = cliente(true);
        go.revocarUsuario("empresa-a", "ana");
        assertThrows(AccesoDenegadoException.class, () -> go.abrirSesionConToken("bueno", "lectura", TTL));
        emitida = Instant.now().plusSeconds(1);
        go.abrirSesionConToken("bueno", "lectura", TTL).close();
    }

    @Test
    void la_transaccion_verifica_el_token_una_vez_aunque_reintente() {
        int[] intentos = {0};
        int r = cliente(true).enTransaccionConToken("bueno", "lectura", TTL, (s, cx) -> {
            if (++intentos[0] == 1) {
                throw new java.sql.SQLException("interbloqueo", "40P01");
            }
            return 7;
        });
        assertEquals(7, r);
        assertEquals(2, abiertas.size());
        assertEquals(1, verificaciones);
    }

    @Test
    void el_rol_en_una_fuente_no_da_acceso_a_otra() {
        ClienteGo go = cliente(true);
        assertThrows(AccesoDenegadoException.class, () -> go.abrirSesionConToken("bueno", "rrhh", "lectura", TTL));
        assertEquals("rrhh:lectura", eventos.eventos().getLast().recurso());
        roles = Set.of("rrhh:lectura");
        assertThrows(AccesoDenegadoException.class, () -> go.abrirSesionConToken("bueno", "lectura", TTL));
        assertThrows(AccesoDenegadoException.class, () -> go.abrirSesionConToken("bueno", "ventas", "lectura", TTL));
        assertThrows(IllegalArgumentException.class, () -> go.abrirSesionConToken("bueno", "RRHH:x", "lectura", TTL));
        assertTrue(abiertas.isEmpty());
        go.abrirSesionConToken("bueno", "rrhh", "lectura", TTL).close();
        assertEquals("rrhh", abiertas.getFirst().fuente());
        assertEquals("lectura", abiertas.getFirst().rol());
    }

    @Test
    void la_fuente_llega_a_la_concesion_por_todos_los_caminos() {
        ClienteGo go = cliente(false);
        try (SesionGo s = go.abrirSesion("empresa-a", "rrhh", "lectura", "ana", TTL)) {
            assertEquals("rrhh", go.resolver(s.token()).orElseThrow().fuente());
        }
        go.enTransaccion("empresa-a", "ventas", "lectura", "ana", TTL, (s, cx) -> 1, PoliticaReintento.POR_DEFECTO);
        go.abrirSesion("empresa-a", "lectura", "ana", TTL).close();
        roles = Set.of("bi:lectura");
        cliente(true).enTransaccionConToken("bueno", "bi", "lectura", TTL, (s, cx) -> 1, PoliticaReintento.POR_DEFECTO);
        assertEquals(List.of("rrhh", "ventas", "principal", "bi"), abiertas.stream().map(Concesion::fuente).toList());
    }
}
