package com.jofrantoba.go.contracts.puerto;

import com.jofrantoba.go.contracts.dto.EventoAuditoria;

/** Puerto: publica un evento de auditoria encadenado hacia el SIEM. */
public interface PublicadorAuditoria {

    void publicar(EventoAuditoria evento);
}
