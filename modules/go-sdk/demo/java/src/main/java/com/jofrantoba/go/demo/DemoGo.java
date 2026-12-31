package com.jofrantoba.go.demo;

import com.jofrantoba.go.adaptador.jdbc.FuenteDatosMultiTenantHikari;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.dto.EventoAuditoria;
import com.jofrantoba.go.contracts.puerto.ProveedorCredencial;
import com.jofrantoba.go.contracts.puerto.RepositorioDescriptor;
import com.jofrantoba.go.cp.adaptador.ListaRevocacionEnMemoria;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
import com.jofrantoba.go.cp.adaptador.PublicadorAuditoriaEnMemoria;
import com.jofrantoba.go.cp.adaptador.RegistroConcesionCifradoEnMemoria;
import com.jofrantoba.go.cp.adaptador.RepositorioPoliticaEnMemoria;
import com.jofrantoba.go.cp.proceso.AutorizarOperacion;
import com.jofrantoba.go.cp.proceso.ProcesoAuditoria;
import com.jofrantoba.go.cp.proceso.ProcesoConcesion;
import com.jofrantoba.go.cp.proceso.RevocarAcceso;
import com.jofrantoba.go.sdk.ClienteGo;
import com.jofrantoba.go.sdk.SesionGo;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * App consumidora del {@code go-sdk-java} (como lo haria un tercero): cablea una vez y usa
 * {@link ClienteGo}. Demuestra el flujo rector contra PostgreSQL real; sale 0 si todo cumple.
 */
public final class DemoGo {

    private static final byte[] K_INDEX = "indice-lab-32-bytes-xxxxxxxxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final byte[] K_SEAL = "sello-lab-32-bytes-aes256-xxxxxx".getBytes(StandardCharsets.UTF_8);
    private static final byte[] K_AUDIT = "clave-cadena-lab-32-bytes-xxxxxx".getBytes(StandardCharsets.UTF_8);

    public static void main(String[] args) throws Exception {
        System.out.println("== Consumidor Java del SDK go-sdk-java (com.jofrantoba.go.sdk) ==");
        try (GenericContainer<?> pg = new GenericContainer<>(DockerImageName.parse("postgres:16-alpine"))
                .withEnv("POSTGRES_USER", "postgres")
                .withEnv("POSTGRES_PASSWORD", "postgres")
                .withEnv("POSTGRES_DB", "appdb")
                .withExposedPorts(5432)
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2))) {

            System.out.println("Arrancando PostgreSQL (Testcontainers)...");
            pg.start();

            // --- Cableado del host (composicion raiz). El SDK no impone infraestructura. ---
            RegistroConcesionCifradoEnMemoria registro = new RegistroConcesionCifradoEnMemoria(K_INDEX, K_SEAL);
            ListaRevocacionEnMemoria revocaciones = new ListaRevocacionEnMemoria();
            ProcesoConcesion concesiones = new ProcesoConcesion(registro, revocaciones);

            Descriptor d = new Descriptor("d1", "empresa-a", "lectura", "POSTGRESQL",
                    pg.getHost(), pg.getMappedPort(5432), "appdb", "SET_ROLE", "static");
            RepositorioDescriptor repo = (e, r) -> Optional.of(d);
            ProveedorCredencial prov = x ->
                    new CredencialEfimera("postgres", "postgres".toCharArray(), "", Instant.now().plusSeconds(3600));

            PublicadorAuditoriaEnMemoria pub = new PublicadorAuditoriaEnMemoria();
            ProcesoAuditoria auditoria = new ProcesoAuditoria(pub, K_AUDIT);
            RepositorioPoliticaEnMemoria politica = new RepositorioPoliticaEnMemoria()
                    .define("empresa-a", "lectura", "SELECT");

            try (FuenteDatosMultiTenantHikari fuente =
                         new FuenteDatosMultiTenantHikari(repo, prov, new PropagadorIdentidadPostgres(), 5)) {

                ClienteGo cliente = ClienteGo.builder()
                        .concesiones(concesiones)
                        .fuente(fuente)
                        .auditoria(auditoria)
                        .autorizador(new AutorizarOperacion(politica, auditoria))
                        .revocador(new RevocarAcceso(revocaciones))
                        .construir();

                // --- Uso del SDK: abrir sesion y operar sin ver secretos ---
                System.out.println("\nabrirSesion(empresa-a, lectura, ana@empresa-a) ...");
                String token;
                try (SesionGo s = cliente.abrirSesion("empresa-a", "lectura", "ana@empresa-a", Duration.ofMinutes(15))) {
                    token = s.token();
                    System.out.println("  token opaco: " + token.substring(0, 8) + "... (no es la llave; no viaja en claro)");
                    comprobar("1".equals(escalar(s.conexion(), "SELECT 1")), "conexion real operativa (SELECT 1)");
                    comprobar("ana@empresa-a".equals(escalar(s.conexion(), "SELECT current_setting('go.usuario_final', true)")),
                            "identidad del usuario final propagada (current_setting)");
                    comprobar(s.permite("SELECT"), "autorizacion: permite SELECT");
                    comprobar(!s.permite("DROP"), "autorizacion default-deny: niega DROP");
                    s.auditar("SELECT", "t_demo");
                    comprobar(!registro.algunBlobContieneTexto("ana@empresa-a"), "GO-01: usuario NO esta en claro en el registro");
                    comprobar(!registro.algunBlobContieneTexto(token), "GO-01: token NO esta en claro en el registro");
                }

                List<EventoAuditoria> ev = pub.eventos();
                comprobar("ABRIR_SESION".equals(ev.get(0).accion()), "auditoria: primer evento ABRIR_SESION");
                comprobar("CERRAR_SESION".equals(ev.get(ev.size() - 1).accion()), "auditoria: ultimo evento CERRAR_SESION");
                comprobar(ProcesoAuditoria.verificarCadena(K_AUDIT, ev), "auditoria: cadena HMAC integra");

                System.out.println("\nrevocarUsuario(empresa-a, ana@empresa-a) ...");
                comprobar(cliente.resolver(token).isPresent(), "token resoluble antes de revocar");
                cliente.revocarUsuario("empresa-a", "ana@empresa-a");
                comprobar(cliente.resolver(token).isEmpty(), "kill switch: token deja de resolver (fail-closed)");
            }

            System.out.println("\n== DEMO Java: OK ==");
        }
    }

    private static void comprobar(boolean ok, String que) {
        System.out.println("  [" + (ok ? "OK" : "FALLO") + "] " + que);
        if (!ok) {
            throw new IllegalStateException("Comprobacion fallida: " + que);
        }
    }

    private static String escalar(Connection cx, String sql) throws SQLException {
        try (var st = cx.prepareStatement(sql); var rs = st.executeQuery()) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private DemoGo() {
    }
}
