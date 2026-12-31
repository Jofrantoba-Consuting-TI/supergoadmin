package com.jofrantoba.go.adaptador.jdbc;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.ProveedorCredencial;
import com.jofrantoba.go.contracts.puerto.RepositorioDescriptor;
import com.jofrantoba.go.cp.adaptador.PropagadorIdentidadPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.sql.Connection;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * ADR-018 · Redimensionado <b>en caliente</b> del pool por (empresa, rol): el techo
 * ({@code maximumPoolSize}) se cambia en tiempo de ejecución vía {@code HikariConfigMXBean},
 * arriba y abajo, sin recrear el pool. Usa PostgreSQL real (Testcontainers); se auto-aborta
 * sin Docker.
 */
class RedimensionarPoolTest {

    private static GenericContainer<?> pg;

    @BeforeAll
    static void arriba() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker no disponible");
        pg = new GenericContainer<>(DockerImageName.parse("postgres:16-alpine"))
                .withEnv("POSTGRES_USER", "postgres")
                .withEnv("POSTGRES_PASSWORD", "postgres")
                .withEnv("POSTGRES_DB", "appdb")
                .withExposedPorts(5432)
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*", 2));
        pg.start();
    }

    @AfterAll
    static void abajo() {
        if (pg != null) pg.stop();
    }

    private static FuenteDatosMultiTenantHikari fuente(int tamanoInicial) {
        Descriptor d = new Descriptor("d1", "empresa-a", "lectura", "POSTGRESQL",
                pg.getHost(), pg.getMappedPort(5432), "appdb", "SET_ROLE", "static");
        RepositorioDescriptor repo = (e, r) -> Optional.of(d);
        ProveedorCredencial prov = x ->
                new CredencialEfimera("postgres", "postgres".toCharArray(), "", Instant.now().plusSeconds(3600));
        return new FuenteDatosMultiTenantHikari(repo, prov, new PropagadorIdentidadPostgres(), tamanoInicial);
    }

    private static Concesion concesion() {
        Instant ahora = Instant.now();
        return new Concesion("c1", "empresa-a", "lectura", "ana@empresa-a", ahora, ahora.plusSeconds(900));
    }

    @Test
    void redimensiona_el_pool_en_caliente_arriba_y_abajo() throws Exception {
        try (FuenteDatosMultiTenantHikari fuente = fuente(5)) {
            // Antes del primer uso el pool no existe.
            assertEquals(0, fuente.maximoActual("empresa-a", "lectura"), "sin pool todavía");

            // El primer préstamo crea el pool con el tamaño inicial.
            try (Connection c = fuente.getConnection(concesion())) {
                assertTrue(c.isValid(3));
            }
            assertEquals(5, fuente.maximoActual("empresa-a", "lectura"), "tamaño inicial");

            // Sube el techo en caliente, sin recrear el pool.
            fuente.redimensionar("empresa-a", "lectura", 12);
            assertEquals(12, fuente.maximoActual("empresa-a", "lectura"), "subió a 12");

            // Baja el techo en caliente.
            fuente.redimensionar("empresa-a", "lectura", 3);
            assertEquals(3, fuente.maximoActual("empresa-a", "lectura"), "bajó a 3");

            // El pool sigue operativo tras redimensionar.
            try (Connection c = fuente.getConnection(concesion())) {
                assertTrue(c.isValid(3), "operativo tras redimensionar");
            }
        }
    }

    @Test
    void redimensionar_un_pool_inexistente_es_noop() {
        try (FuenteDatosMultiTenantHikari fuente = fuente(5)) {
            fuente.redimensionar("empresa-x", "rol-y", 10); // no lanza
            assertEquals(0, fuente.maximoActual("empresa-x", "rol-y"), "sigue sin existir");
        }
    }

    @Test
    void tamano_invalido_es_rechazado() {
        try (FuenteDatosMultiTenantHikari fuente = fuente(5)) {
            assertThrows(IllegalArgumentException.class,
                    () -> fuente.redimensionar("empresa-a", "lectura", 0),
                    "tamaño < 1 debe rechazarse");
        }
    }
}
