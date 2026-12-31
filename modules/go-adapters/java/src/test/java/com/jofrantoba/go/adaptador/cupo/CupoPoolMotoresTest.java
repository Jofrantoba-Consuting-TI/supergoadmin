package com.jofrantoba.go.adaptador.cupo;

import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadMysql;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadMultimotor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import redis.clients.jedis.JedisPooled;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** CR-G3-9 · El cupo limita las conexiones abiertas en MySQL, SQL Server y Oracle, medido en cada servidor. */
class CupoPoolMotoresTest {

    private static final String CLAVE = "Clave_Lab_2026";
    private static GenericContainer<?> valkey;
    private static JedisPooled jedis;

    @BeforeAll
    static void arriba() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        valkey = new GenericContainer<>(DockerImageName.parse("valkey/valkey:8.1-alpine")).withExposedPorts(6379);
        valkey.start();
        jedis = new JedisPooled(valkey.getHost(), valkey.getMappedPort(6379));
    }

    @AfterAll
    static void abajo() {
        if (jedis != null) jedis.close();
        if (valkey != null) valkey.stop();
    }

    @Test
    void mysql() throws Exception {
        try (var c = motor("mysql:8.0", 3306, ".*ready for connections.*port: 3306.*")
                .withEnv("MYSQL_ROOT_PASSWORD", CLAVE)) {
            c.start();
            try (Connection admin = admin(c, "jdbc:mysql://127.0.0.1:%d/?allowPublicKeyRetrieval=true&useSSL=false", 3306, "root",
                    "create database bd",
                    // En claro, el driver de Java no acepta el método de acceso por defecto de MySQL 8.
                    "create user 'app'@'%' identified with mysql_native_password by '" + CLAVE + "'",
                    "grant all on bd.* to 'app'@'%'")) {
                EscalarConCupo.verificar(jedis, "MYSQL", c.getMappedPort(3306), "bd", "app", CLAVE,
                        new PropagadorIdentidadMysql(), "select sleep(0.01)", admin,
                        "select count(*) from information_schema.processlist where user = 'app'");
            }
        }
    }

    @Test
    void sqlserver() throws Exception {
        try (var c = motor("mcr.microsoft.com/mssql/server:2022-latest", 1433, ".*Recovery is complete.*")
                .withEnv("ACCEPT_EULA", "Y").withEnv("MSSQL_SA_PASSWORD", CLAVE)) {
            c.start();
            try (Connection admin = admin(c, "jdbc:sqlserver://127.0.0.1:%d;encrypt=false", 1433, "sa",
                    "create login app with password = '" + CLAVE + "'")) {
                EscalarConCupo.verificar(jedis, "SQLSERVER", c.getMappedPort(1433), "master", "app", CLAVE,
                        new PropagadorIdentidadMultimotor(), "waitfor delay '00:00:00.010'", admin,
                        "select count(*) from sys.dm_exec_sessions where login_name = 'app'");
            }
        }
    }

    @Test
    void oracle() throws Exception {
        try (var c = motor("gvenzl/oracle-xe:21.3.0-slim-faststart", 1521, ".*DATABASE IS READY TO USE!.*")
                .withEnv("ORACLE_PASSWORD", CLAVE)) {
            c.start();
            try (Connection admin = admin(c, "jdbc:oracle:thin:@//127.0.0.1:%d/XEPDB1", 1521, "system",
                    "create user app identified by \"" + CLAVE + "\"", "grant create session to app")) {
                EscalarConCupo.verificar(jedis, "ORACLE", c.getMappedPort(1521), "XEPDB1", "app", CLAVE,
                        new PropagadorIdentidadMultimotor(), "begin dbms_session.sleep(0.01); end;", admin,
                        "select count(*) from v$session where username = 'APP'");
            }
        }
    }

    private static GenericContainer<?> motor(String imagen, int puerto, String listo) {
        return new GenericContainer<>(DockerImageName.parse(imagen)).withExposedPorts(puerto)
                .waitingFor(Wait.forLogMessage(listo, 1).withStartupTimeout(Duration.ofMinutes(4)));
    }

    private static Connection admin(GenericContainer<?> c, String url, int puerto, String usuario, String... alta)
            throws Exception {
        Connection cx = DriverManager.getConnection(String.format(url, c.getMappedPort(puerto)), usuario, CLAVE);
        try (Statement s = cx.createStatement()) {
            for (String sql : alta) {
                s.execute(sql);
            }
        }
        return cx;
    }
}
