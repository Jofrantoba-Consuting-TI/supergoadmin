package com.jofrantoba.go.contracts.puerto;

import com.jofrantoba.go.contracts.dto.CredencialEnUso;

import java.time.Duration;
import java.util.List;

/**
 * Puerto: generación vigente del pool por (empresa, rol) y credenciales en uso de cada una.
 * El rol es el de su fuente ({@link com.jofrantoba.go.contracts.dto.Fuentes#rolCalificado}).
 * Compartido por todas las réplicas. Es la base de la rotación <b>sin conexiones huérfanas</b>.
 */
public interface RegistroGeneracion {

    /** Generación vigente; 0 si nunca se rotó. */
    long actual(String empresa, String rol);

    /** Abre una generación nueva, estrictamente mayor que la anterior, y la devuelve. */
    long avanzar(String empresa, String rol);

    /**
     * Anota una credencial en uso. Es <b>atómico</b> respecto de {@link #avanzar}: devuelve
     * {@code false} (y no anota) si su generación ya no es la vigente. Por eso, tras avanzar,
     * ninguna réplica atrasada puede sumar conexiones de una generación vieja.
     */
    boolean registrar(CredencialEnUso uso);

    /** Quita la anotación: la conexión física ya se cerró. Idempotente. */
    void retirar(CredencialEnUso uso);

    /** Credenciales aún en uso de generaciones menores que {@code generacion}. */
    List<CredencialEnUso> anteriores(String empresa, String rol, long generacion);

    /**
     * Ordena a las réplicas cerrar ya, aunque estén en uso, las conexiones de generaciones menores
     * que {@code generacion}. Mientras no se ordene, esperan a que la aplicación las devuelva.
     */
    void exigirCierre(String empresa, String rol, long generacion);

    /** Las generaciones menores que este valor deben cerrarse ya; 0 si nunca se ordenó. */
    long cierreExigido(String empresa, String rol);

    /** Toma el turno de rotación programada: {@code true} para una sola réplica por vigencia. */
    boolean tomarTurno(String empresa, String rol, Duration vigencia);
}
