package com.jofrantoba.go.adaptador.cupo;

import java.time.Duration;
import java.util.Collection;
import java.util.List;

/**
 * Cupo de conexiones <b>abiertas</b> por base de datos en todo el clúster (CR-G3-9, clave {@code go:{e}:cupo}).
 * Cada conexión física lleva un permiso desde antes de abrirse hasta después de cerrarse, también
 * mientras está ociosa: así, al escalar réplicas o servicios de un mismo tenant, el total no supera
 * el límite en la BD. Es <b>fail-closed</b>: sin permiso no se abre.
 *
 * <p>{@code empresa} es la empresa en su fuente principal; en las demás, el
 * {@link com.jofrantoba.go.contracts.dto.Fuentes#ambitoCupo}: cada una lleva su propia cuenta.
 *
 * <p>Un <i>participante</i> es un pool. Los permisos vencen si no se renuevan: los de una réplica
 * caída se liberan solos, o quedan <b>inciertos</b> y siguen contando hasta comprobar el cierre
 * ({@link ControlCuposValkey#reteniendoInciertos}). Todas las operaciones son atómicas.
 */
public interface ControlCupos {

    /**
     * Toma un permiso. Si no hay, el participante queda anotado en espera por un momento, y quien
     * tenga más conexiones que él no puede adelantársele.
     */
    boolean adquirir(String empresa, String participante, String permiso);

    /**
     * Extiende la vigencia de los permisos indicados (puede ser ninguno). Los que se hubieran perdido
     * se vuelven a anotar, porque sus conexiones siguen abiertas.
     *
     * @return {@code true} si otro participante espera un lugar o si se superó el límite
     */
    boolean renovar(String empresa, String participante, Collection<String> permisos);

    /**
     * Pregunta si esta conexión debe cerrarse para dar su lugar a otro. Si responde {@code true}, el
     * permiso queda "cerrándose": sigue contando hasta {@link #liberar}.
     *
     * @param ociosa        nadie la está usando: se cede a cualquiera que espere
     * @param turnoCumplido ya sirvió un tiempo mínimo: se cede a quien no tiene ninguna
     */
    boolean ceder(String empresa, String participante, String permiso, boolean ociosa, boolean turnoCumplido);

    /** Devuelve el permiso, ya cerrada la conexión física. Idempotente. */
    void liberar(String empresa, String participante, String permiso);

    /** Devuelve un permiso con el que no se llegó a abrir nada: su lugar queda libre en el acto. */
    default void descartar(String empresa, String participante, String permiso) {
        liberar(empresa, participante, permiso);
    }

    /**
     * Anota qué sesión de BD se va a abrir con el permiso, para poder comprobar después si se cerró. Va
     * <b>antes</b> de abrir; si falla, no se abre.
     */
    default void abriendo(String empresa, String participante, String permiso, SesionBd sesion) {
    }

    /**
     * La sesión anotada con {@link #abriendo} ya está abierta.
     *
     * @return {@code false} si mientras se abría se perdió el lugar: hay que cerrarla
     */
    default boolean abierta(String empresa, String participante, String permiso) {
        return true;
    }

    /**
     * <b>No se sabe</b> si la sesión sigue abierta en la BD: la apertura se cortó a medias o el cierre falló. Si el
     * control {@linkplain #retiene() retiene}, el lugar sigue ocupado hasta comprobarlo; si no, se libera. Idempotente.
     */
    default void dudoso(String empresa, String participante, String permiso) {
        liberar(empresa, participante, permiso);
    }

    /** ¿Conserva los lugares cuya sesión no consta como cerrada? Solo así el límite es una garantía. */
    default boolean retiene() {
        return false;
    }

    /** Lo que le falta a este control para usarse en producción; vacío = nada. */
    default List<String> problemasProduccion() {
        return List.of("el control de cupos no es compartido por las réplicas");
    }

    /**
     * La autoridad <b>releva</b> (fencing) a un participante: por ejemplo, cuando concilió que sus sesiones ya no están.
     * Desde ese momento ese participante no puede tomar, renovar ni abrir; sus permisos vencen y se concilian. Una
     * instancia <b>nueva</b> del mismo participante, con una generación posterior, no se ve afectada: así un participante
     * viejo no reaparece ocupando lugares. Idempotente.
     */
    default void fencer(String empresa, String participante) {
    }

    /** Conexiones contabilizadas para la empresa: abiertas, abriéndose o cerrándose. */
    long enUso(String empresa);

    /** Cuánto dura un permiso sin renovarse. */
    Duration vigencia();
}
