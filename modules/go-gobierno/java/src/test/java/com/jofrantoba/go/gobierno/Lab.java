package com.jofrantoba.go.gobierno;

import com.jofrantoba.go.gobierno.proceso.Actor;
import com.jofrantoba.go.gobierno.repositorio.Bd;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Set;

/** Un PostgreSQL con el esquema real. El servicio se conecta con su usuario de permisos mínimos. */
final class Lab implements AutoCloseable {

    static final Actor ADMIN = new Actor("ada", "*", Set.of(Actor.ADMIN));
    static final Actor APROBADOR = new Actor("beto", "*", Set.of(Actor.APROBADOR));

    final GenericContainer<?> pg = new GenericContainer<>("postgres:16-alpine").withEnv("POSTGRES_PASSWORD", "postgres").withExposedPorts(5432)
            .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));

    Lab() throws Exception {
        pg.start();
        try (Connection c = admin("postgres"); var s = c.createStatement()) {
            s.execute("CREATE ROLE go_gobierno LOGIN PASSWORD 'gobierno'");
        }
    }

    /** El ejemplo, apuntando a este PostgreSQL. */
    String local(String yaml) {
        return yaml.replace("host: db-prod", "host: 127.0.0.1").replace("port: 5432", "port: " + pg.getMappedPort(5432));
    }

    String url(String bd) {
        return "jdbc:postgresql://127.0.0.1:" + pg.getMappedPort(5432) + "/" + bd;
    }

    Connection admin(String bd) throws SQLException {
        return DriverManager.getConnection(url(bd), "postgres", "postgres");
    }

    /** Crea una base de gobierno vacía. */
    Bd gobierno(String nombre) throws Exception {
        try (Connection c = admin("postgres"); var s = c.createStatement()) {
            s.execute("CREATE DATABASE " + nombre);
        }
        try (Connection c = admin(nombre); var s = c.createStatement()) {
            s.execute(Files.readString(Path.of("../../go-adapters/sql/definiciones-pool.sql")));
            s.execute(Files.readString(Path.of("../sql/gobierno.sql")));
            s.execute(Files.readString(Path.of("../sql/permisos.sql")));
        }
        PGSimpleDataSource d = new PGSimpleDataSource();
        d.setUrl(url(nombre));
        d.setUser("go_gobierno");
        d.setPassword("gobierno");
        return new Bd(d);
    }

    /** Las pruebas lo editan línea a línea; en un checkout de Windows llega con CRLF, así que se normaliza a LF. */
    static String ejemplo() throws Exception {
        return Files.readString(Path.of("../ejemplos/tiendapay.yaml")).replace("\r\n", "\n");
    }

    static String uno(Connection c, String sql) throws SQLException {
        try (var s = c.createStatement(); var r = s.executeQuery(sql)) {
            return r.next() ? r.getString(1) : null;
        }
    }

    @Override
    public void close() {
        pg.stop();
    }
}
