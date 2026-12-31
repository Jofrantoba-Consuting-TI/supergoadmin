package com.jofrantoba.go.adaptador.transporte;

/**
 * Modo de transporte de un canal de infraestructura (BD, Valkey, OpenBao). Es el
 * <b>atributo</b> que activa o desactiva TLS <b>sin tocar</b> el contrato {@code go-contracts}:
 * vive en el borde (Opción A), no en el DTO {@link com.jofrantoba.go.contracts.dto.Descriptor}.
 *
 * <ul>
 *   <li>{@link #TLS} — canal cifrado con cadena verificada (GO-19, TLS 1.3). Es el
 *       <b>valor por defecto</b> de {@link PoliticaTransporte}: <i>nacemos seguros</i>.</li>
 *   <li>{@link #PLANO} — canal en claro. Es un <b>opt-out explícito</b>, pensado para empresas
 *       cuya infraestructura aún no está bajo TLS y necesitan integrar GO mientras tanto.</li>
 * </ul>
 */
public enum ModoTransporte {
    PLANO,
    TLS;

    public boolean esTls() {
        return this == TLS;
    }
}
