package com.jofrantoba.go.contracts.puerto;

/** Puerto: revoca en el gestor de secretos una credencial dinámica por su lease. Idempotente. */
public interface RevocadorCredencial {

    void revocar(String leaseId);
}
