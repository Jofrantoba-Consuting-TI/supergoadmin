package com.jofrantoba.go.adaptador.rotacion;

import com.jofrantoba.go.contracts.puerto.RegistroGeneracion;
import com.jofrantoba.go.contracts.puerto.RevocadorCredencial;

import java.time.Duration;

/**
 * Participación de una réplica en la rotación.
 *
 * @param replica       nombre de la instancia (diagnóstico)
 * @param intervalo     cada cuánto consulta la generación vigente; acota cuánto tarda en enterarse
 * @param limiteDrenaje tope <b>local</b> para cerrar a la fuerza las conexiones anteriores;
 *                      {@code null} = sin tope: espera a que se devuelvan o a que el plano de
 *                      control ordene el cierre. Un tope local prevalece sobre una rotación sin forzar.
 */
public record OpcionesRotacion(RegistroGeneracion registro, RevocadorCredencial revocador, String replica,
                               Duration intervalo, Duration limiteDrenaje) {

    /** Consulta cada segundo y sin tope local: cuándo forzar lo decide el plano de control. */
    public static OpcionesRotacion porDefecto(RegistroGeneracion registro, RevocadorCredencial revocador,
                                              String replica) {
        return new OpcionesRotacion(registro, revocador, replica, Duration.ofSeconds(1), null);
    }
}
