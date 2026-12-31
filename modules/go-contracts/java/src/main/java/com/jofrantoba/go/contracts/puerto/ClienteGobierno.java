package com.jofrantoba.go.contracts.puerto;

import com.jofrantoba.go.contracts.dto.AmbitoAcceso;
import com.jofrantoba.go.contracts.dto.Autorizacion;

import java.util.List;
import java.util.Optional;

/** Puerto: pregunta al plano de control qué puede usar <b>esta</b> aplicación, identificada por el canal. */
public interface ClienteGobierno {

    /**
     * Una respuesta por ámbito, en el mismo orden; vacía = denegado.
     *
     * @throws RuntimeException si no se pudo preguntar. No equivale a una negativa
     */
    List<Optional<Autorizacion>> autorizar(List<AmbitoAcceso> ambitos);
}
