package com.jofrantoba.go.adaptador.transporte;

import java.util.Objects;

/**
 * Política de transporte por canal: decide, de forma <b>independiente</b> para cada
 * dependencia, si el canal va en {@link ModoTransporte#TLS} o {@link ModoTransporte#PLANO}.
 * Las 2³ combinaciones son expresables sin tocar el núcleo ni el contrato (Opción A: el
 * transporte se decide y aplica en el borde).
 *
 * <p><b>Nacemos seguros.</b> El constructor de conveniencia {@link #segura()} pone los tres
 * canales en TLS. Desactivar TLS es siempre un acto <b>explícito</b> (p.ej. {@link #sinTlsBd()}),
 * nunca un olvido.
 *
 * <p>El frente HTTP/HTTPS del BFF es una plataforma aparte (HAB-21 / SPA+BFF) y no se gobierna
 * aquí; su conmutación http↔https es la misma idea aplicada al borde web.
 *
 * @param bd      transporte al motor de BD del cliente (infra del cliente: varía por empresa)
 * @param valkey  transporte al registro Valkey (infra propia de GO)
 * @param openbao transporte al proveedor de credenciales OpenBao (infra propia de GO)
 */
public record PoliticaTransporte(ModoTransporte bd, ModoTransporte valkey, ModoTransporte openbao) {

    public PoliticaTransporte {
        Objects.requireNonNull(bd, "modo de transporte de BD");
        Objects.requireNonNull(valkey, "modo de transporte de Valkey");
        Objects.requireNonNull(openbao, "modo de transporte de OpenBao");
    }

    /** Política <b>segura por defecto</b>: los tres canales en TLS (GO-19). */
    public static PoliticaTransporte segura() {
        return new PoliticaTransporte(ModoTransporte.TLS, ModoTransporte.TLS, ModoTransporte.TLS);
    }

    /** Todos los canales en claro. Opt-out total y explícito (lab / empresa sin infra TLS aún). */
    public static PoliticaTransporte enClaro() {
        return new PoliticaTransporte(ModoTransporte.PLANO, ModoTransporte.PLANO, ModoTransporte.PLANO);
    }

    public PoliticaTransporte conBd(ModoTransporte modo) {
        return new PoliticaTransporte(modo, valkey, openbao);
    }

    public PoliticaTransporte conValkey(ModoTransporte modo) {
        return new PoliticaTransporte(bd, modo, openbao);
    }

    public PoliticaTransporte conOpenbao(ModoTransporte modo) {
        return new PoliticaTransporte(bd, valkey, modo);
    }

    /** Opt-out explícito del canal BD (empresa sin TLS), conservando los demás seguros. */
    public PoliticaTransporte sinTlsBd() {
        return conBd(ModoTransporte.PLANO);
    }

    public PoliticaTransporte sinTlsValkey() {
        return conValkey(ModoTransporte.PLANO);
    }

    public PoliticaTransporte sinTlsOpenbao() {
        return conOpenbao(ModoTransporte.PLANO);
    }
}
