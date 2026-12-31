package com.jofrantoba.go.sdk;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.puerto.FuenteDatosMultiTenant;
import com.jofrantoba.go.cp.adaptador.ListaRevocacionEnMemoria;
import com.jofrantoba.go.cp.adaptador.PublicadorAuditoriaEnMemoria;
import com.jofrantoba.go.cp.adaptador.RegistroConcesionCifradoEnMemoria;
import com.jofrantoba.go.cp.adaptador.RepositorioPoliticaEnMemoria;
import com.jofrantoba.go.cp.proceso.AccesoDenegadoException;
import com.jofrantoba.go.cp.proceso.AutorizarOperacion;
import com.jofrantoba.go.cp.proceso.ProcesoAuditoria;
import com.jofrantoba.go.cp.proceso.ProcesoConcesion;
import com.jofrantoba.go.cp.proceso.RevocarAcceso;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Composición del flujo rector por la fachada {@link ClienteGo}, con adaptadores dobles (sin
 * infraestructura): emitir → conexión sin credenciales → auditar → autorizar → revocar → cerrar.
 * Paridad con la suite .NET del SDK.
 */
class FlujoFachadaTest {

    private static final byte[] K_INDEX = "indice-lab-32-bytes-xxxxxxxxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final byte[] K_SEAL = "sello-lab-32-bytes-aes256-xxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final byte[] K_AUDIT = "clave-cadena-lab-32-bytes-xxxxxx".getBytes(StandardCharsets.UTF_8);

    /** Fuente stub: entrega conexiones falsas (Proxy) y registra la concesión y los cierres. */
    private static final class FuenteFake implements FuenteDatosMultiTenant {
        Concesion ultimaConcesion;
        final List<Boolean> cerradas = new ArrayList<>();

        @Override
        public Connection getConnection(Concesion c) {
            ultimaConcesion = c;
            final int idx = cerradas.size();
            cerradas.add(false);
            return (Connection) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class[]{Connection.class},
                    (p, m, a) -> switch (m.getName()) {
                        case "close" -> { cerradas.set(idx, true); yield null; }
                        case "isClosed" -> cerradas.get(idx);
                        case "toString" -> "ConexionFalsa";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == a[0];
                        default -> {
                            Class<?> rt = m.getReturnType();
                            if (rt == boolean.class) yield false;
                            if (rt.isPrimitive()) yield 0;
                            yield null;
                        }
                    });
        }
    }

    private RegistroConcesionCifradoEnMemoria registro;
    private FuenteFake fuente;
    private PublicadorAuditoriaEnMemoria pub;

    private ClienteGo nuevoCliente() {
        registro = new RegistroConcesionCifradoEnMemoria(K_INDEX, K_SEAL);
        ListaRevocacionEnMemoria revocaciones = new ListaRevocacionEnMemoria();
        ProcesoConcesion concesiones = new ProcesoConcesion(registro, revocaciones);
        fuente = new FuenteFake();
        pub = new PublicadorAuditoriaEnMemoria();
        ProcesoAuditoria auditoria = new ProcesoAuditoria(pub, K_AUDIT);
        RepositorioPoliticaEnMemoria politica = new RepositorioPoliticaEnMemoria()
                .define("empresa-a", "lectura", "SELECT");
        return ClienteGo.builder()
                .concesiones(concesiones)
                .fuente(fuente)
                .auditoria(auditoria)
                .autorizador(new AutorizarOperacion(politica, auditoria))
                .revocador(new RevocarAcceso(revocaciones))
                .construir();
    }

    @Test
    void abrir_sesion_emite_conecta_audita_y_no_filtra_secretos() {
        ClienteGo cliente = nuevoCliente();

        try (SesionGo s = cliente.abrirSesion("empresa-a", "lectura", "ana@empresa-a", Duration.ofMinutes(15))) {
            assertNotNull(s.token());
            assertFalse(s.token().isBlank());
            assertEquals("ana@empresa-a", s.concesion().usuarioFinal());
            assertEquals("ana@empresa-a", fuente.ultimaConcesion.usuarioFinal()); // la fuente recibió la concesión
            assertFalse(s.conexion().toString().isEmpty());
            assertEquals("ABRIR_SESION", pub.eventos().get(0).accion());

            // GO-01: ni el usuario ni el token están en claro en el registro cifrado
            assertFalse(registro.algunBlobContieneTexto("ana@empresa-a"));
            assertFalse(registro.algunBlobContieneTexto(s.token()));
        }
    }

    @Test
    void autorizacion_es_default_deny() {
        ClienteGo cliente = nuevoCliente();
        try (SesionGo s = cliente.abrirSesion("empresa-a", "lectura", "ana@empresa-a", Duration.ofMinutes(15))) {
            assertTrue(s.permite("SELECT"));
            assertFalse(s.permite("DROP"));
            assertThrows(AccesoDenegadoException.class, () -> s.exigir("DROP"));
        }
    }

    @Test
    void revocar_usuario_corta_la_resolucion_del_token() {
        ClienteGo cliente = nuevoCliente();
        String token;
        try (SesionGo s = cliente.abrirSesion("empresa-a", "lectura", "ana@empresa-a", Duration.ofMinutes(30))) {
            token = s.token();
            assertTrue(cliente.resolver(token).isPresent());
        }
        cliente.revocarUsuario("empresa-a", "ana@empresa-a");
        assertTrue(cliente.resolver(token).isEmpty()); // fail-closed tras el corte
    }

    @Test
    void cerrar_la_sesion_devuelve_la_conexion_y_audita() {
        ClienteGo cliente = nuevoCliente();
        SesionGo s = cliente.abrirSesion("empresa-a", "lectura", "ana@empresa-a", Duration.ofMinutes(15));

        s.close();

        assertTrue(fuente.cerradas.get(0), "la conexión se devuelve/cierra al cerrar la sesión");
        List<com.jofrantoba.go.contracts.dto.EventoAuditoria> ev = pub.eventos();
        assertEquals("CERRAR_SESION", ev.get(ev.size() - 1).accion());
        assertTrue(ProcesoAuditoria.verificarCadena(K_AUDIT, ev)); // cadena íntegra (ABRIR → CERRAR)
    }

    @Test
    void el_builder_exige_concesiones_y_fuente() {
        assertThrows(IllegalStateException.class, () -> ClienteGo.builder().construir());

        ProcesoConcesion concesiones = new ProcesoConcesion(new RegistroConcesionCifradoEnMemoria(K_INDEX, K_SEAL));
        assertThrows(IllegalStateException.class, () -> ClienteGo.builder().concesiones(concesiones).construir());
    }
}
