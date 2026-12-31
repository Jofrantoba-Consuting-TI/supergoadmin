package com.jofrantoba.go.cp.proceso;

import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.dto.Fuentes;

/**
 * Plan de conexion resuelto por GO: el {@link Descriptor} (a donde) y la
 * {@link CredencialEfimera} (con que credencial dinamica). El secreto vive
 * aqui solo el instante de abrir el pool; no cruza la frontera.
 */
public record PlanConexion(Descriptor descriptor, CredencialEfimera credencial) {

    /**
     * URL JDBC base derivada del descriptor, por motor (PostgreSQL · MySQL · SQL Server). Los
     * parámetros de conexión (SSL/encrypt, etc.) los añade el borde ({@code AbridorConexion}),
     * no el núcleo. SQL Server usa una forma distinta ({@code ;databaseName=…}).
     */
    public String jdbcUrl() {
        String host = descriptor.host();
        int puerto = descriptor.puerto();
        String bd = descriptor.baseDatos();
        return switch (descriptor.motor()) {
            case "POSTGRESQL" -> "jdbc:postgresql://" + host + ":" + puerto + "/" + bd;
            case "MYSQL" -> "jdbc:mysql://" + host + ":" + puerto + "/" + bd;
            case "SQLSERVER" -> "jdbc:sqlserver://" + host + ":" + puerto + ";databaseName=" + bd;
            case "ORACLE" -> "jdbc:oracle:thin:@//" + host + ":" + puerto + "/" + bd;
            default -> throw new IllegalArgumentException("motor no soportado: " + descriptor.motor());
        };
    }

    /** Clave de pool (empresa, rol de su fuente, version): el pool se reusa; la version sube al rotar. */
    public ClavePool clavePool() {
        return new ClavePool(descriptor.empresa(),
                Fuentes.rolCalificado(descriptor.fuente(), descriptor.rol()), "1");
    }

    public record ClavePool(String empresa, String rol, String version) {
    }
}
