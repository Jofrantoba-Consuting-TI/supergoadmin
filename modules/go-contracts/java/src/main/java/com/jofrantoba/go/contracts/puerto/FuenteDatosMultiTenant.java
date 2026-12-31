package com.jofrantoba.go.contracts.puerto;

import com.jofrantoba.go.contracts.dto.Concesion;

import java.sql.Connection;
import java.util.List;

/**
 * Puerto de cara a la app: obtiene una conexión ya resuelta por GO para una
 * {@link Concesion} (descriptor + credencial efímera + identidad propagada). La
 * concesión porta la identidad (empresa, rol, usuario final) con la que GO resuelve
 * el pool y propaga la identidad al abrir.
 *
 * <p>NUNCA acepta usuario/clave del llamador: una sobrecarga {@code getConnection(user,
 * pass)} debe lanzar excepción (regla GO-08).
 *
 * <p><i>Nota de alcance:</i> en el esqueleto de INC-01 la concesión se pasa explícita;
 * la forma ambiental {@code getConnection()} (concesión del contexto de la petición,
 * D3) es un refinamiento posterior con un portador de contexto.
 */
public interface FuenteDatosMultiTenant {

    Connection getConnection(Concesion concesion);

    /**
     * Pasa a modo producción: desde aquí rechaza las bases sin cifrar.
     *
     * @return lo que le falta para usarse en producción; vacío = nada
     */
    default List<String> exigirProduccion() {
        return List.of("la fuente de datos no declara si es apta para producción");
    }
}
