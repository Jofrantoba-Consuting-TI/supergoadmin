package com.jofrantoba.go.gobierno;

import com.jofrantoba.go.gobierno.proceso.ProcesoCuentas;
import com.jofrantoba.go.gobierno.proceso.ProcesoCuentas.Cuenta;
import com.jofrantoba.go.gobierno.proceso.ProcesoCuentas.Origen;
import com.jofrantoba.go.gobierno.repositorio.Bd;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Las claves antiguas en los cuatro motores: se ven, se retiran cortando lo abierto, y se pueden reactivar. */
class CuentasE2ETest {

    private static final String CLAVE = "Clave_Lab_2026";
    private static Lab lab;
    private static Bd bd;

    @BeforeAll
    static void arriba() throws Exception {
        lab = new Lab();
        bd = lab.gobierno("gobierno");
    }

    @AfterAll
    static void abajo() {
        lab.close();
    }

    private static GenericContainer<?> motor(String imagen, int puerto, String listo) {
        return new GenericContainer<>(imagen).withExposedPorts(puerto)
                .waitingFor(Wait.forLogMessage(listo, 1).withStartupTimeout(Duration.ofMinutes(4)));
    }

    @Test
    void postgresql() throws Exception {
        probar(lab.url("postgres"), "postgres", "postgres", "app_vieja", "v-cert-x", "respaldo", "CREATE ROLE \"%s\" LOGIN PASSWORD '" + CLAVE + "'");
    }

    @Test
    void mysql() throws Exception {
        try (var c = motor("mysql:8.0", 3306, ".*ready for connections.*port: 3306.*").withEnv("MYSQL_ROOT_PASSWORD", CLAVE)) {
            c.start();
            probar("jdbc:mysql://127.0.0.1:" + c.getMappedPort(3306) + "/?allowPublicKeyRetrieval=true&useSSL=false", "root", CLAVE,
                    "app_vieja", "v-cert-x", "respaldo", "CREATE USER '%s'@'%%' IDENTIFIED BY '" + CLAVE + "'");
        }
    }

    @Test
    void sqlserver() throws Exception {
        try (var c = motor("mcr.microsoft.com/mssql/server:2022-latest", 1433, ".*Recovery is complete.*").withEnv("ACCEPT_EULA", "Y").withEnv("MSSQL_SA_PASSWORD", CLAVE)) {
            c.start();
            probar("jdbc:sqlserver://127.0.0.1:" + c.getMappedPort(1433) + ";encrypt=false", "sa", CLAVE,
                    "app_vieja", "v-cert-x", "respaldo", "CREATE LOGIN [%s] WITH PASSWORD = '" + CLAVE + "'");
        }
    }

    @Test
    void oracle() throws Exception {
        try (var c = motor("gvenzl/oracle-xe:21.3.0-slim-faststart", 1521, ".*DATABASE IS READY TO USE!.*").withEnv("ORACLE_PASSWORD", CLAVE)) {
            c.start();
            probar("jdbc:oracle:thin:@//127.0.0.1:" + c.getMappedPort(1521) + "/XEPDB1", "system", CLAVE,
                    "APP_VIEJA", "V_CERT_X", "RESPALDO", "CREATE USER \"%s\" IDENTIFIED BY \"" + CLAVE + "\"", "GRANT CREATE SESSION TO \"%s\"");
        }
    }

    private static void probar(String url, String admin, String claveAdmin, String vieja, String deOpenBao, String respaldo, String... alta) throws Exception {
        try (Connection a = DriverManager.getConnection(url, admin, claveAdmin); var s = a.createStatement()) {
            for (String u : new String[]{vieja, deOpenBao, respaldo}) {
                for (String sql : alta) {
                    s.execute(String.format(sql, u));
                }
            }
        }
        var p = new ProcesoCuentas(bd, url, admin, claveAdmin, Set.of(respaldo));
        String ping = url.contains("oracle") ? "select 1 from dual" : "select 1";
        try (Connection s1 = DriverManager.getConnection(url, vieja, CLAVE); Connection s2 = DriverManager.getConnection(url, vieja, CLAVE);
             Connection otra = DriverManager.getConnection(url, deOpenBao, CLAVE)) {
            Map<String, Cuenta> l = mapa(p);
            System.out.println("[GO-CUENTAS] " + url.split(":")[1] + ": " + l.values());
            assertEquals(Origen.ANTIGUA, l.get(vieja).origen());
            assertEquals(2, l.get(vieja).sesiones());
            assertEquals(Origen.OPENBAO, l.get(deOpenBao).origen());
            assertEquals(1, l.get(deOpenBao).sesiones());
            assertEquals(Origen.ADMINISTRACION, l.get(respaldo).origen());

            for (String no : new String[]{deOpenBao, respaldo, "no_existe", "x\"; DROP ROLE y"}) {
                assertThrows(IllegalArgumentException.class, () -> p.retirar("local:ada", no, "limpieza"), no);
            }
            assertThrows(IllegalArgumentException.class, () -> p.retirar("local:ada", vieja, " "), "sin motivo");
            var sinPermiso = new ProcesoCuentas(bd, url, deOpenBao, CLAVE, Set.of());
            assertThrows(IllegalStateException.class, sinPermiso::listar, "sin permiso debe fallar, no decir que nadie la usa");

            p.retirar("local:ada", vieja, "pagos-api ya usa GO");
            assertThrows(SQLException.class, () -> Lab.uno(s1, ping));
            assertThrows(SQLException.class, () -> Lab.uno(s2, ping));
            assertThrows(SQLException.class, () -> DriverManager.getConnection(url, vieja, CLAVE));
            assertEquals("1", Lab.uno(otra, ping));
            Cuenta tras = mapa(p).get(vieja);
            assertTrue(tras == null || !tras.activa(), "" + tras);
        }
        p.reactivar("local:ada", vieja, "faltaba un proceso nocturno");
        DriverManager.getConnection(url, vieja, CLAVE).close();
        try (Connection c = lab.admin("gobierno")) {
            assertEquals("ACCOUNT_DISABLE started,ACCOUNT_DISABLE ok,ACCOUNT_ENABLE started,ACCOUNT_ENABLE ok", Lab.uno(c,
                    "select string_agg(action || ' ' || result, ',' order by id) from go_audit.audit_event where resource like '" + url.split("[?;]")[0] + " %'"));
        }
    }

    private static Map<String, Cuenta> mapa(ProcesoCuentas p) {
        return p.listar().stream().collect(Collectors.toMap(Cuenta::nombre, Function.identity()));
    }
}
