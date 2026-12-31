package com.jofrantoba.go.cp.adaptador;

import com.jofrantoba.go.contracts.dto.EventoAuditoria;
import com.jofrantoba.go.contracts.puerto.SoloPruebas;
import com.jofrantoba.go.contracts.puerto.PublicadorAuditoria;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Adaptador Control-Out de {@link PublicadorAuditoria} para dev/test: acumula los
 * eventos en orden de publicación (append-only). En producción lo reemplaza un
 * adaptador a una tabla append-only / WORM, sin tocar Process.
 */
public final class PublicadorAuditoriaEnMemoria implements PublicadorAuditoria, SoloPruebas {

    private final List<EventoAuditoria> eventos = new CopyOnWriteArrayList<>();

    @Override
    public void publicar(EventoAuditoria evento) {
        eventos.add(evento);
    }

    /** Vista inmutable de la cadena publicada, en orden. */
    public List<EventoAuditoria> eventos() {
        return List.copyOf(eventos);
    }
}
