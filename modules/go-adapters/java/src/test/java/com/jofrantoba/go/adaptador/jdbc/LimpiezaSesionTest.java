package com.jofrantoba.go.adaptador.jdbc;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.PropagadorIdentidad;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadMultimotor;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Lo que un usuario deja en la sesión no llega al siguiente: transacción, identidad, rol, tablas temporales
 * y ajustes. Se comprueba en la <b>misma</b> conexión física. Paridad con LimpiezaSesionE2E de .NET.
 */
class LimpiezaSesionTest {

    private static final String CLAVE = "Clave_Lab_2026";
    private static final String FALLA = "(falla)";

    /** @param ensuciar lo que hace el primer usuario; @param esperado consulta → lo que debe ver el siguiente */
    private record Caso(String motor, int puerto, String bd, String id, String abrirTx, List<String> ensuciar,
                        Map<String, String> esperado) {
    }

    private static Map<String, String> mapa(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    @Test
    void postgres() throws Exception {
        try (var c = motor("postgres:16-alpine", 5432, ".*database system is ready to accept connections.*", 2)
                .withEnv("POSTGRES_PASSWORD", CLAVE)) {
            c.start();
            try (Connection admin = admin(c, "jdbc:postgresql://127.0.0.1:%d/postgres", 5432, "postgres",
                    "create role app login password '" + CLAVE + "'", "create role otro", "grant otro to app",
                    "create table datos(a int)", "grant all on datos to app, otro")) {
                verificar(admin, new Caso("POSTGRESQL", c.getMappedPort(5432), "postgres", "select pg_backend_pid()", "begin",
                        List.of("create temp table t(a int)", "select pg_advisory_lock(7)", "listen canal",
                                "set session characteristics as transaction isolation level serializable",
                                "set search_path to pg_catalog", "set role otro"),
                        mapa("select current_user", "app", "show search_path", "\"$user\", public",
                                "show transaction_isolation", "read committed", "select count(*) from pg_temp.t", FALLA,
                                "select count(*) from pg_locks where locktype = 'advisory'", "0",
                                "select count(*) from pg_listening_channels()", "0",
                                "select coalesce(current_setting('go.usuario_final', true), '')", "")));
                congelada(c, "POSTGRESQL", 5432, "postgres");
            }
        }
    }

    @Test
    void mysql() throws Exception {
        try (var c = motor("mysql:8.0", 3306, ".*ready for connections.*port: 3306.*", 1)
                .withEnv("MYSQL_ROOT_PASSWORD", CLAVE)) {
            c.start();
            try (Connection admin = admin(c, "jdbc:mysql://127.0.0.1:%d/?allowPublicKeyRetrieval=true&useSSL=false", 3306, "root",
                    "create database bd", "create table bd.datos(a int)",
                    "create user 'app'@'%' identified with mysql_native_password by '" + CLAVE + "'",
                    "grant all on bd.* to 'app'@'%'", "use bd")) {
                verificar(admin, new Caso("MYSQL", c.getMappedPort(3306), "bd", "select connection_id()", "start transaction",
                        List.of("create temporary table t(a int)", "set @otra = 1", "select get_lock('L', 0)",
                                "set session sql_mode = ''", "set session transaction isolation level serializable"),
                        mapa("select @otra", "", "select @go_usuario_final", "", "select count(*) from t", FALLA,
                                "select is_free_lock('L')", "1", "select locate('STRICT_TRANS', @@sql_mode) > 0", "1",
                                "select @@transaction_isolation", "REPEATABLE-READ")));
                congelada(c, "MYSQL", 3306, "bd");
            }
        }
    }

    @Test
    void sqlserver() throws Exception {
        try (var c = motor("mcr.microsoft.com/mssql/server:2022-latest", 1433, ".*Recovery is complete.*", 1)
                .withEnv("ACCEPT_EULA", "Y").withEnv("MSSQL_SA_PASSWORD", CLAVE)) {
            c.start();
            try (Connection admin = admin(c, "jdbc:sqlserver://127.0.0.1:%d;encrypt=false", 1433, "sa",
                    "create login app with password = '" + CLAVE + "'", "create database bd", "use bd",
                    "create user app for login app", "create user otro without login", "grant impersonate on user::otro to app",
                    "create table datos(a int)", "grant select, insert on datos to app")) {
                verificar(admin, new Caso("SQLSERVER", c.getMappedPort(1433), "bd", "select @@spid", "begin tran",
                        List.of("create table #t(a int)", "create table #con_guion(a int)", "set lock_timeout 77",
                                "set transaction isolation level serializable", "execute as user = 'otro'"),
                        mapa("select user_name()", "app", "select @@lock_timeout", "-1",
                                "select count(*) from #t", FALLA, "select count(*) from #con_guion", FALLA,
                                "select transaction_isolation_level from sys.dm_exec_sessions where session_id = @@spid", "2",
                                "select cast(session_context(N'go_usuario_final') as varchar(50))", "")));
            }
        }
    }

    @Test
    void oracle() throws Exception {
        try (var c = motor("gvenzl/oracle-xe:21.3.0-slim-faststart", 1521, ".*DATABASE IS READY TO USE!.*", 1)
                .withEnv("ORACLE_PASSWORD", CLAVE)) {
            c.start();
            try (Connection admin = admin(c, "jdbc:oracle:thin:@//127.0.0.1:%d/XEPDB1", 1521, "system",
                    "create user app identified by \"" + CLAVE + "\" quota unlimited on users", "grant create session to app",
                    "create table app.datos(a number)", "create package app.p as v number := 0; end;",
                    "create function app.pv return number is begin return p.v; end;",
                    "alter session set current_schema = app")) {
                verificar(admin, new Caso("ORACLE", c.getMappedPort(1521), "XEPDB1",
                        "select sys_context('USERENV', 'SESSIONID') from dual", null,
                        List.of("begin p.v := 5; end;", "alter session set isolation_level = serializable"),
                        mapa("select pv from dual", "0",
                                "select sys_context('USERENV', 'CLIENT_IDENTIFIER') from dual", "")));
            }
        }
    }

    private static void verificar(Connection admin, Caso k) throws Exception {
        PropagadorIdentidad real = new PropagadorIdentidadMultimotor().paraMotor(k.motor());
        AtomicBoolean limpia = new AtomicBoolean(true);
        PropagadorIdentidad conNadie = new PropagadorIdentidad() { // con "nadie" se ve la identidad que quedó
            @Override
            public Connection aplicar(Connection cx, Concesion c) {
                return c.usuarioFinal().equals("nadie") ? cx : real.aplicar(cx, c);
            }

            @Override
            public void revertir(Connection cx) {
                if (limpia.get()) {
                    real.revertir(cx);
                }
            }
        };
        try (var fuente = new FuenteDatosMultiTenantHikari(
                (e, r) -> Optional.of(new Descriptor("d", e, r, k.motor(), "127.0.0.1", k.puerto(), k.bd(), "SET_ROLE", "x")),
                d -> new CredencialEfimera("app", CLAVE.toCharArray(), "", Instant.now().plusSeconds(3600)), conNadie, 1)) {
            Map<String, String> visto = new LinkedHashMap<>();
            String id;
            try (Connection cx = abrir(fuente, "ana")) {
                id = leer(cx, k.id());
                for (String sql : k.ensuciar()) {
                    ejecutar(cx, sql);
                }
            }
            try (Connection cx = abrir(fuente, "nadie")) {
                for (String q : k.esperado().keySet()) {
                    visto.put(q, leer(cx, q));
                }
                assertEquals(k.esperado(), visto);
                assertEquals(id, leer(cx, k.id()), "debe ser la misma conexión: limpiar no es cerrar");
            }

            try (Connection cx = abrir(fuente, "ana")) { // transacción sin terminar
                cx.setAutoCommit(false);
                ejecutar(cx, "insert into datos values (1)");
            }
            try (Connection cx = abrir(fuente, "nadie")) {
                ejecutar(cx, "insert into datos values (2)");
                assertEquals("1", leer(admin, "select count(*) from datos"), "lo del siguiente se confirma y lo anterior no");
            }
            if (k.abrirTx() != null) {
                conTextoAbierto(fuente, admin, k);
            }
            double con = medir(fuente);
            limpia.set(false);
            System.out.printf("[GO-LIMPIEZA] %s: %.2f ms por préstamo y devolución; sin limpiar, %.2f%n", k.motor(), con, medir(fuente));
        }
    }

    /** Con la BD sin responder, devolver la conexión tarda lo acotado, y al volver se atiende con otra. */
    private static void congelada(GenericContainer<?> c, String motor, int puerto, String bd) throws Exception {
        PropagadorIdentidad p = new PropagadorIdentidadMultimotor().paraMotor(motor);
        try (var fuente = new FuenteDatosMultiTenantHikari(
                (e, r) -> Optional.of(new Descriptor("d", e, r, motor, "127.0.0.1", c.getMappedPort(puerto), bd, "SET_ROLE", "x")),
                d -> new CredencialEfimera("app", CLAVE.toCharArray(), "", Instant.now().plusSeconds(3600)), p, 1)) {
            for (boolean conTx : new boolean[]{false, true}) {
                Connection cx = abrir(fuente, "ana");
                if (conTx) {
                    cx.setAutoCommit(false);
                    ejecutar(cx, "insert into datos values (9)");
                }
                var docker = DockerClientFactory.instance().client();
                docker.pauseContainerCmd(c.getContainerId()).exec();
                long t = System.nanoTime();
                try {
                    cx.close();
                } finally {
                    docker.unpauseContainerCmd(c.getContainerId()).exec();
                }
                double s = (System.nanoTime() - t) / 1e9;
                System.out.printf("[GO-LIMPIEZA] %s congelada, transacción %s: %.1f s%n", motor, conTx, s);
                assertTrue(s < 12, "devolver tardó " + s + " s");
                abrir(fuente, "ana").close();
            }
        }
    }

    private static double medir(FuenteDatosMultiTenantHikari fuente) throws SQLException {
        for (int i = 0; i < 300; i++) {
            abrir(fuente, "ana").close(); // calentamiento
        }
        long t = System.nanoTime();
        for (int i = 0; i < 1000; i++) {
            abrir(fuente, "ana").close();
        }
        return (System.nanoTime() - t) / 1e9;
    }

    private static void conTextoAbierto(FuenteDatosMultiTenantHikari fuente, Connection admin, Caso k) throws SQLException {
            try (Connection cx = abrir(fuente, "ana")) { // la misma, abierta con texto: el driver no la anuncia
                ejecutar(cx, k.abrirTx());
                ejecutar(cx, "insert into datos values (3)");
            }
            try (Connection cx = abrir(fuente, "nadie")) {
                ejecutar(cx, "insert into datos values (4)");
                assertEquals("2", leer(admin, "select count(*) from datos"), "ídem, con la transacción abierta con texto");
            }
    }

    private static Connection abrir(FuenteDatosMultiTenantHikari f, String usuario) {
        return f.getConnection(new Concesion("c", "empresa-a", "lectura", usuario, Instant.now(), Instant.now().plusSeconds(60)));
    }

    private static void ejecutar(Connection cx, String sql) throws SQLException {
        try (Statement s = cx.createStatement()) {
            s.execute(sql);
        }
    }

    private static String leer(Connection cx, String sql) {
        try (Statement s = cx.createStatement(); ResultSet r = s.executeQuery(sql)) {
            r.next();
            String v = r.getString(1);
            return v == null ? "" : v;
        } catch (SQLException e) {
            return FALLA;
        }
    }

    private static GenericContainer<?> motor(String imagen, int puerto, String listo, int veces) {
        return new GenericContainer<>(imagen).withExposedPorts(puerto)
                .waitingFor(Wait.forLogMessage(listo, veces).withStartupTimeout(Duration.ofMinutes(4)));
    }

    private static Connection admin(GenericContainer<?> c, String url, int puerto, String usuario, String... alta)
            throws SQLException {
        Connection cx = DriverManager.getConnection(String.format(url, c.getMappedPort(puerto)), usuario, CLAVE);
        for (String sql : alta) {
            ejecutar(cx, sql);
        }
        return cx;
    }
}
