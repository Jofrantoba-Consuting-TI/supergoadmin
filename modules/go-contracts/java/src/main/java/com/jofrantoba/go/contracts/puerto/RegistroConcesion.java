package com.jofrantoba.go.contracts.puerto;

import com.jofrantoba.go.contracts.dto.Concesion;

import java.time.Duration;
import java.util.Optional;

/**
 * Puerto: almacen distribuido de concesiones. Lo DEFINE Process; lo implementa
 * Control-Out (p.ej. Valkey). La llave es un indice derivado del token opaco
 * (HMAC), nunca el token en claro.
 */
public interface RegistroConcesion {

    void guardar(Concesion concesion, String tokenOpaco, Duration ttl);

    Optional<Concesion> resolver(String tokenOpaco);

    void revocar(String tokenOpaco);
}
