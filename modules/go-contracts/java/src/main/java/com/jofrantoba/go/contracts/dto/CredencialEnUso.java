package com.jofrantoba.go.contracts.dto;

/**
 * Rastro de una credencial dinámica que respalda <b>una</b> conexión física abierta. Permite
 * saber, tras rotar, qué queda vivo de generaciones anteriores. <b>Nunca</b> lleva el secreto.
 *
 * @param id         identificador único de la conexión física
 * @param rol        rol dentro de su fuente ({@link Fuentes#rolCalificado})
 * @param generacion generación del pool que la abrió
 * @param leaseId    lease a revocar; vacío si la credencial es estática (usuario compartido)
 * @param replica    instancia que la abrió (diagnóstico)
 * @param destino    dónde se abrió ({@link Descriptor#destino}); vacío si no se sabe
 */
public record CredencialEnUso(
        String id,
        String empresa,
        String rol,
        long generacion,
        String usuario,
        String leaseId,
        String replica,
        String destino) {

    public CredencialEnUso(String id, String empresa, String rol, long generacion, String usuario, String leaseId, String replica) {
        this(id, empresa, rol, generacion, usuario, leaseId, replica, "");
    }

    /** Una credencial estática la comparten varias generaciones: su usuario no se puede cortar. */
    public boolean estatica() {
        return leaseId == null || leaseId.isBlank();
    }
}
