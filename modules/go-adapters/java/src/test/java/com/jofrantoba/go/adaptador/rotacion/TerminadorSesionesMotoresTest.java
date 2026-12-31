package com.jofrantoba.go.adaptador.rotacion;

import com.jofrantoba.go.adaptador.jdbc.FuenteDatosMultiTenantHikari;
import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadMysql;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
import java.time.Instant;
import java.util.Optional;
import com.jofrantoba.go.contracts.dto.Descriptor;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Corte de sesiones en cada motor real: cierra las abiertas, impide volver a entrar y respeta a los demás. */
class TerminadorSesionesMotoresTest {

    private static final String CLAVE = "Clave_Lab_2026";

    @Test
    void postgresql() throws Exception {
        try (GenericContainer<?> c = contenedor("postgres:16-alpine", 5432).withEnv("POSTGRES_PASSWORD", CLAVE)
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2))) {
            c.start();
            String url = "jdbc:postgresql://" + c.getHost() + ":" + c.getMappedPort(5432) + "/postgres";
            verificar("POSTGRESQL", url, "postgres", "v-app-1", "v-app-2",
                    "CREATE ROLE \"%s\" LOGIN PASSWORD '" + CLAVE + "'");

            // Usuario borrado con la sesión abierta: la sesión sobrevive y hay que cortarla aparte.
            try (Connection admin = DriverManager.getConnection(url, "postgres", CLAVE)) {
                ejecutar(admin, "CREATE ROLE \"v-app-3\" LOGIN PASSWORD '" + CLAVE + "'");
                Connection huerfana = DriverManager.getConnection(url, "v-app-3", CLAVE);
                ejecutar(admin, "DROP ROLE \"v-app-3\"");
                ejecutar(huerfana, "select 1");
                huerfana.close();
            }
            soloCortaSusHuerfanas("POSTGRESQL", url, "postgres", c.getMappedPort(5432), "postgres",
                    "CREATE ROLE \"v-app-4\" LOGIN PASSWORD '" + CLAVE + "'", "DROP ROLE \"v-app-4\"");
        }
    }

    @Test
    void mysql() throws Exception {
        try (GenericContainer<?> c = contenedor("mysql:8.0", 3306).withEnv("MYSQL_ROOT_PASSWORD", CLAVE)
                .waitingFor(Wait.forLogMessage(".*ready for connections.*port: 3306.*", 1))) {
            c.start();
            verificar("MYSQL", "jdbc:mysql://" + c.getHost() + ":" + c.getMappedPort(3306)
                            + "/?allowPublicKeyRetrieval=true&useSSL=false", "root", "v-app-1", "v-app-2",
                    "CREATE USER '%s'@'%%' IDENTIFIED BY '" + CLAVE + "'");
            soloCortaSusHuerfanas("MYSQL", "jdbc:mysql://" + c.getHost() + ":" + c.getMappedPort(3306)
                            + "/?allowPublicKeyRetrieval=true&useSSL=false", "root", c.getMappedPort(3306), "",
                    "CREATE USER 'v-app-4'@'%' IDENTIFIED WITH mysql_native_password BY '" + CLAVE + "'", "DROP USER 'v-app-4'@'%'");
        }
    }

    @Test
    void sqlserver() throws Exception {
        try (GenericContainer<?> c = contenedor("mcr.microsoft.com/mssql/server:2022-latest", 1433)
                .withEnv("ACCEPT_EULA", "Y").withEnv("MSSQL_SA_PASSWORD", CLAVE)
                .waitingFor(Wait.forLogMessage(".*Recovery is complete.*", 1))) {
            c.start();
            verificar("SQLSERVER", "jdbc:sqlserver://" + c.getHost() + ":" + c.getMappedPort(1433)
                            + ";encrypt=false", "sa", "v-app-1", "v-app-2",
                    "CREATE LOGIN [%s] WITH PASSWORD = '" + CLAVE + "'");
        }
    }

    @Test
    void oracle() throws Exception {
        try (GenericContainer<?> c = contenedor("gvenzl/oracle-xe:21.3.0-slim-faststart", 1521)
                .withEnv("ORACLE_PASSWORD", CLAVE)
                .waitingFor(Wait.forLogMessage(".*DATABASE IS READY TO USE!.*", 1)
                        .withStartupTimeout(java.time.Duration.ofMinutes(4)))) { // en equipos cargados pasa de 60 s
            c.start();
            verificar("ORACLE", "jdbc:oracle:thin:@//" + c.getHost() + ":" + c.getMappedPort(1521) + "/XEPDB1",
                    "system", "V_APP_1", "V_APP_2",
                    "CREATE USER \"%s\" IDENTIFIED BY \"" + CLAVE + "\"", "GRANT CREATE SESSION TO \"%s\"");
        }
    }

    /** Dos sesiones de un usuario borrado: una es del pool, abierta por el pool real, y la otra no tiene que ver con GO. */
    private static void soloCortaSusHuerfanas(String motor, String url, String admin, int puerto, String bd, String alta,
                                              String baja) throws Exception {
        Descriptor d = new Descriptor("d", "e", "r", motor, "127.0.0.1", puerto, bd, "SET_ROLE", "x");
        Instant ahora = Instant.now();
        try (Connection a = DriverManager.getConnection(url, admin, CLAVE)) {
            ejecutar(a, alta);
            try (var pool = new FuenteDatosMultiTenantHikari((e, r) -> Optional.of(d),
                    x -> new CredencialEfimera("v-app-4", CLAVE.toCharArray(), "", ahora.plusSeconds(3600)),
                    motor.equals("MYSQL") ? new PropagadorIdentidadMysql() : new PropagadorIdentidadPostgres(), 1);
                 Connection propia = pool.getConnection(new Concesion("c", "e", "r", "ana", ahora, ahora.plusSeconds(900)));
                 Connection ajena = DriverManager.getConnection(url, "v-app-4", CLAVE)) {
                ejecutar(a, baja);
                int n = new TerminadorSesionesJdbc(x -> DriverManager.getConnection(url, admin, CLAVE)).terminarHuerfanas(d);
                System.out.println("[GO-HUERFANAS] " + motor + ": terminadas " + n + " de 2 sesiones huérfanas (1 es de GO)");
                ejecutar(ajena, "select 1");
                assertThrows(SQLException.class, () -> ejecutar(propia, "select 1"));
                assertEquals(1, n);
            }
        }
    }

    private static void verificar(String motor, String url, String admin, String u, String otro, String... alta)
            throws Exception {
        Descriptor d = descriptor(motor);
        TerminadorSesionesJdbc t = new TerminadorSesionesJdbc(x -> DriverManager.getConnection(url, admin, CLAVE));
        try (Connection a = DriverManager.getConnection(url, admin, CLAVE)) {
            for (String usuario : new String[]{u, otro}) {
                for (String sql : alta) {
                    ejecutar(a, String.format(sql, usuario));
                }
            }
        }
        String ping = motor.equals("ORACLE") ? "select 1 from dual" : "select 1";
        Connection s1 = DriverManager.getConnection(url, u, CLAVE);
        Connection s2 = DriverManager.getConnection(url, u, CLAVE);
        try (Connection ajena = DriverManager.getConnection(url, otro, CLAVE)) {
            assertEquals(2, t.contar(d, u));
            assertEquals(2, t.contarPosibles(d, u));
            if (!motor.equals("POSTGRESQL")) { // sin permiso para ver las ajenas debe fallar, no decir cero
                var sinPermiso = new TerminadorSesionesJdbc(x -> DriverManager.getConnection(url, otro, CLAVE));
                assertThrows(RuntimeException.class, () -> sinPermiso.contarPosibles(d, u));
            }
            assertEquals(0, t.terminar(d, u), "no debe quedar ninguna sesión");
            assertEquals(0, t.contar(d, u));
            assertThrows(SQLException.class, () -> ejecutar(s1, ping));
            assertThrows(SQLException.class, () -> ejecutar(s2, ping));
            assertThrows(SQLException.class, () -> DriverManager.getConnection(url, u, CLAVE), "no puede volver a entrar");
            ejecutar(ajena, ping); // otro usuario no se ve afectado
            assertEquals(1, t.contar(d, otro));
            assertEquals(0, t.terminar(d, "NO_EXISTE"));
            assertEquals(0, t.terminarHuerfanas(d));
            assertThrows(IllegalArgumentException.class, () -> t.terminar(d, "x\"; DROP ROLE y"));
        }
    }

    private static GenericContainer<?> contenedor(String imagen, int puerto) {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        return new GenericContainer<>(DockerImageName.parse(imagen)).withExposedPorts(puerto)
                .withStartupTimeout(Duration.ofMinutes(4));
    }

    private static Descriptor descriptor(String motor) {
        return new Descriptor("d", "e", "r", motor, "h", 1, "bd", "SET_ROLE", "x");
    }

    private static void ejecutar(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }
}
