package com.jofrantoba.go.gobierno;

import com.jofrantoba.go.adaptador.gobierno.MaterialMtls;
import com.jofrantoba.go.adaptador.identidad.VerificadorIdentidadJwt;
import com.jofrantoba.go.adaptador.identidad.VerificadorIdentidadJwt.ClaimsIdentidad;
import com.jofrantoba.go.adaptador.openbao.ProveedorCredencialOpenBao;
import com.jofrantoba.go.adaptador.openbao.RevocadorCredencialOpenBao;
import com.jofrantoba.go.adaptador.openbao.SesionOpenBao;
import com.jofrantoba.go.adaptador.transporte.ModoTransporte;
import com.jofrantoba.go.gobierno.control.ServidorGobierno;
import com.jofrantoba.go.gobierno.proceso.Actor;
import com.jofrantoba.go.gobierno.proceso.ProcesoAutorizar;
import com.jofrantoba.go.gobierno.proceso.ProcesoConcesiones;
import com.jofrantoba.go.gobierno.proceso.ProcesoCredenciales;
import com.jofrantoba.go.gobierno.proceso.ProcesoCuentas;
import com.jofrantoba.go.gobierno.proceso.ProcesoDefiniciones;
import com.jofrantoba.go.gobierno.repositorio.Bd;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * {@code servir} · {@code exportar} (a la salida estándar) · {@code restaurar <archivo>} · {@code cuentas} ·
 * {@code cuentas-retirar <cuenta> <motivo>} · {@code cuentas-reactivar <cuenta> <motivo>}, configurado por variables
 * {@code GO_GOBIERNO_*} (ver README). La clave de BD se lee de un archivo, no de una variable.
 */
public final class Principal {

    private Principal() {
    }

    public static void main(String[] args) throws Exception {
        String orden = args.length == 0 ? "servir" : args[0];
        HikariDataSource central = central();
        Bd bd = new Bd(central);
        ProcesoDefiniciones definiciones = new ProcesoDefiniciones(bd);
        String operador = "local:" + System.getProperty("user.name");
        switch (orden) {
            case "exportar" -> System.out.write(definiciones.exportar(new Actor(operador, "*", Set.of(Actor.AUDITOR))).getBytes("UTF-8"));
            case "restaurar" -> System.out.println(definiciones.restaurar(operador, Files.readString(Path.of(args[1]))).size() + " documentos");
            case "cuentas" -> cuentas(bd).listar().forEach(c -> System.out.printf("%-14s %-9s %3d  %s  %s%n",
                    c.origen(), c.activa() ? "activa" : "bloqueada", c.sesiones(), c.nombre(), c.programas()));
            case "cuentas-retirar" -> cuentas(bd).retirar(operador, args[1], args[2]);
            case "cuentas-reactivar" -> cuentas(bd).reactivar(operador, args[1], args[2]);
            case "servir" -> {
                MaterialMtls identidad = material("CONFIANZA");
                ServidorGobierno s = new ServidorGobierno(
                        new ProcesoAutorizar(bd, Duration.ofSeconds(Long.parseLong(opcional("VIGENCIA_SEGUNDOS", "60")))),
                        new ProcesoConcesiones(bd), definiciones, credenciales(bd),
                        new VerificadorIdentidadJwt(URI.create(exigida("IDP_CLAVES")), exigida("IDP_EMISOR"), exigida("IDP_AUDIENCIA"),
                                ClaimsIdentidad.keycloak(), "true".equals(opcional("LAB_IDP_SIN_TLS", "")) ? ModoTransporte.PLANO : ModoTransporte.TLS),
                        identidad,
                        Integer.parseInt(opcional("PUERTO_APLICACIONES", "8443")), Integer.parseInt(opcional("PUERTO_PERSONAS", "8444")));
                s.iniciar();
                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    s.close();
                    central.close();
                }));
                System.out.println("LISTO aplicaciones=" + s.puertoAplicaciones() + " personas=" + s.puertoPersonas());
                return;
            }
            default -> throw new IllegalArgumentException("orden desconocida: " + orden);
        }
        System.out.flush();
        central.close();
    }

    private static MaterialMtls material(String confianza) {
        return new MaterialMtls(Path.of(exigida("CERTIFICADO")), Path.of(exigida("CLAVE")), Path.of(exigida(confianza)));
    }

    /** Con OPENBAO, este servicio entrega las credenciales de BD y las aplicaciones no necesitan permisos allí. */
    private static ProcesoCredenciales credenciales(Bd bd) {
        String nodos = opcional("OPENBAO", "");
        if (nodos.isEmpty()) {
            return null;
        }
        SesionOpenBao s = new SesionOpenBao(Arrays.stream(nodos.split(",")).map(n -> URI.create(n.strip())).toList(), material("OPENBAO_CONFIANZA"),
                exigida("OPENBAO_ROL"), Duration.ofSeconds(5));
        return new ProcesoCredenciales(bd, new ProveedorCredencialOpenBao(s), new RevocadorCredencialOpenBao(s));
    }

    /** La base que se revisa no es la de gobierno: tiene su propia URL y una cuenta de administración. */
    private static ProcesoCuentas cuentas(Bd bd) throws Exception {
        return new ProcesoCuentas(bd, exigida("CUENTAS_BD"), exigida("CUENTAS_USUARIO"), Files.readString(Path.of(exigida("CUENTAS_CLAVE_ARCHIVO"))).strip(),
                Arrays.stream(opcional("CUENTAS_CONSERVAR", "").split(",")).map(String::strip).filter(n -> !n.isEmpty()).collect(Collectors.toSet()));
    }

    private static HikariDataSource central() throws Exception {
        HikariConfig c = new HikariConfig();
        c.setJdbcUrl(exigida("BD"));
        c.setUsername(exigida("BD_USUARIO"));
        c.setPassword(Files.readString(Path.of(exigida("BD_CLAVE_ARCHIVO"))).strip());
        c.setMaximumPoolSize(10);
        c.setConnectionTimeout(3000);
        return new HikariDataSource(c);
    }

    private static String exigida(String nombre) {
        String v = System.getenv("GO_GOBIERNO_" + nombre);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException("falta GO_GOBIERNO_" + nombre);
        }
        return v;
    }

    private static String opcional(String nombre, String porDefecto) {
        String v = System.getenv("GO_GOBIERNO_" + nombre);
        return v == null || v.isBlank() ? porDefecto : v;
    }
}
