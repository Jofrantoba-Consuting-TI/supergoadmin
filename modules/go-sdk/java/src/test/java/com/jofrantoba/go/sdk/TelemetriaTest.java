package com.jofrantoba.go.sdk;

import com.jofrantoba.go.contracts.dto.EventoTelemetria;
import com.jofrantoba.go.contracts.dto.IdentidadVerificada;
import com.jofrantoba.go.contracts.puerto.CupoAgotado;
import com.jofrantoba.go.contracts.puerto.VerificadorIdentidad.IdentidadRechazadaException;
import com.jofrantoba.go.cp.adaptador.ListaRevocacionEnMemoria;
import com.jofrantoba.go.cp.adaptador.RegistroConcesionCifradoEnMemoria;
import com.jofrantoba.go.cp.proceso.AccesoDenegadoException;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Qué publica la fachada en cada desenlace (ADR-019). Paridad con TelemetriaTests de .NET. */
class TelemetriaTest {

    private static final class SinCupo extends RuntimeException implements CupoAgotado {
    }

    private static final Duration TTL = Duration.ofMinutes(5);
    private static final byte[] K = "clave-lab-de-32-bytes-xxxxxxxxxx".getBytes(StandardCharsets.UTF_8);

    private final List<EventoTelemetria> eventos = new ArrayList<>();
    private RuntimeException falla;
    private boolean publicadorRoto;
    private Instant expira = Instant.now().plusSeconds(3600);

    private ClienteGo cliente() {
        var revocaciones = new ListaRevocacionEnMemoria();
        return ClienteGo.builder()
                .concesiones(new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K, K), revocaciones))
                .fuente(c -> {
                    if (falla != null) {
                        throw falla;
                    }
                    return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                            new Class[]{Connection.class}, (p, m, a) -> m.getReturnType() == boolean.class ? true : null);
                })
                .revocador(new RevocarAcceso(revocaciones))
                .verificador(token -> {
                    if (!token.equals("bueno")) {
                        throw new IdentidadRechazadaException("no", null);
                    }
                    return new IdentidadVerificada("ana", "empresa-a", Set.of("lectura", "rrhh:lectura"),
                            Instant.now().minusSeconds(10), expira);
                })
                .telemetria(e -> {
                    if (publicadorRoto) {
                        throw new IllegalStateException("sin telemetría");
                    }
                    eventos.add(e);
                })
                .construir();
    }

    private List<String> vistos() {
        List<String> v = eventos.stream().map(e -> e.empresa() + " " + (e.rol() == null ? "" : e.rol()) + " "
                + e.operacion().atributo() + " " + e.resultado().atributo()).toList();
        eventos.clear();
        return v;
    }

    @Test
    void publica_cada_paso_y_por_que_no_se_abrio() {
        ClienteGo go = cliente();
        String token;
        try (SesionGo s = go.abrirSesionConToken("bueno", "rrhh", "lectura", TTL)) {
            token = s.token();
        }
        assertEquals(List.of("empresa-a rrhh:lectura resolver_concesion ok", "empresa-a rrhh:lectura abrir_pool ok"), vistos());

        assertThrows(IdentidadRechazadaException.class, () -> go.abrirSesionConToken("malo", "lectura", TTL));
        assertThrows(AccesoDenegadoException.class, () -> go.abrirSesionConToken("bueno", "admin", TTL));
        assertEquals(List.of("desconocida lectura resolver_concesion denegado", "empresa-a admin resolver_concesion denegado"), vistos());

        falla = new SinCupo();
        assertThrows(SinCupo.class, () -> go.abrirSesionConToken("bueno", "lectura", TTL));
        falla = new UnsupportedOperationException();
        assertThrows(UnsupportedOperationException.class, () -> go.abrirSesionConToken("bueno", "lectura", TTL));
        assertEquals(List.of("empresa-a lectura resolver_concesion ok", "empresa-a lectura cupo denegado",
                "empresa-a lectura resolver_concesion ok", "empresa-a lectura abrir_pool fail_closed"), vistos());

        assertTrue(go.resolver(token).isPresent());
        go.revocarUsuario("empresa-a", "ana");
        assertTrue(go.resolver(token).isEmpty());
        assertThrows(AccesoDenegadoException.class, () -> go.abrirSesionConToken("bueno", "lectura", TTL)); // revocado
        assertEquals(List.of("empresa-a rrhh:lectura resolver_concesion ok", "empresa-a  revocar ok",
                "desconocida  resolver_concesion denegado", "empresa-a lectura resolver_concesion denegado"), vistos());

        expira = Instant.now().minusSeconds(1);
        assertThrows(IdentidadRechazadaException.class, () -> cliente().abrirSesionConToken("bueno", "lectura", TTL)); // vencido
        assertEquals(List.of("empresa-a lectura resolver_concesion denegado"), vistos());
    }

    @Test
    void si_falla_la_telemetria_la_sesion_se_abre_igual() {
        publicadorRoto = true;
        ClienteGo go = cliente();
        try (SesionGo s = go.abrirSesionConToken("bueno", "lectura", TTL)) {
            assertTrue(go.resolver(s.token()).isPresent());
        }
        assertThrows(IdentidadRechazadaException.class, () -> go.abrirSesionConToken("malo", "lectura", TTL)); // el error original
    }
}
