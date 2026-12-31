package com.jofrantoba.go.cp.proceso;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.Fuentes;
import com.jofrantoba.go.contracts.puerto.ListaRevocacion;
import com.jofrantoba.go.contracts.puerto.RegistroConcesion;
import com.jofrantoba.go.contracts.puerto.SoloPruebas;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Caso de uso <b>EmitirConcesion</b> (y resolver / revocar). Pertenece a <b>Process</b>
 * (ADR-001 MPC-Limpio): depende solo del puerto {@link RegistroConcesion}; no conoce
 * Valkey, OpenBao ni criptografia — eso vive en los adaptadores Control-Out.
 *
 * <p>El token es <b>opaco</b> (>= 256 bits aleatorios); el adaptador lo convierte en un
 * indice ciego y guarda la concesion <b>cifrada</b>. {@link #resolver} es <b>fail-closed</b>.
 */
public final class ProcesoConcesion {

    private static final SecureRandom RNG = new SecureRandom();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    /** Lista de revocación neutra: nada revocado (para usos sin kill switch). */
    private static final ListaRevocacion SIN_REVOCACION = new ListaRevocacion() {
        @Override public void revocarEmpresa(String empresa, Instant cuando) { }
        @Override public void revocarUsuario(String empresa, String usuarioFinal, Instant cuando) { }
        @Override public Optional<Instant> revocadoEmpresa(String empresa) { return Optional.empty(); }
        @Override public Optional<Instant> revocadoUsuario(String empresa, String usuarioFinal) { return Optional.empty(); }
    };

    private final RegistroConcesion registro;
    private final ListaRevocacion revocaciones;
    private final Clock clock;

    public ProcesoConcesion(RegistroConcesion registro) {
        this(registro, SIN_REVOCACION, Clock.systemUTC());
    }

    public ProcesoConcesion(RegistroConcesion registro, Clock clock) {
        this(registro, SIN_REVOCACION, clock);
    }

    public ProcesoConcesion(RegistroConcesion registro, ListaRevocacion revocaciones) {
        this(registro, revocaciones, Clock.systemUTC());
    }

    public ProcesoConcesion(RegistroConcesion registro, ListaRevocacion revocaciones, Clock clock) {
        this.registro = registro;
        this.revocaciones = revocaciones;
        this.clock = clock;
    }

    /** Lo que falta para usarlo en producción; vacío = nada. */
    public List<String> problemasProduccion() {
        List<String> faltan = new ArrayList<>();
        if (registro instanceof SoloPruebas) {
            faltan.add("las concesiones se guardan en la memoria de una réplica");
        }
        if (revocaciones == SIN_REVOCACION) {
            faltan.add("las concesiones no consultan ninguna lista de revocación");
        } else if (revocaciones instanceof SoloPruebas) {
            faltan.add("las revocaciones solo las ve la réplica que las recibe");
        }
        return faltan;
    }

    /** Emite una concesion para (empresa, rol, usuarioFinal) con vigencia {@code ttl}. */
    public ResultadoEmision emitir(String empresa, String rol, String usuarioFinal, Duration ttl) {
        return emitir(empresa, Fuentes.PRINCIPAL, rol, usuarioFinal, ttl);
    }

    /** Como la anterior, para una fuente de la empresa. */
    public ResultadoEmision emitir(String empresa, String fuente, String rol, String usuarioFinal, Duration ttl) {
        Instant ahora = clock.instant();
        Concesion c = new Concesion(
                UUID.randomUUID().toString(),
                empresa, rol, usuarioFinal,
                ahora, ahora.plus(ttl), fuente);
        String token = nuevoTokenOpaco();
        registro.guardar(c, token, ttl);
        return new ResultadoEmision(token, c);
    }

    /** Resuelve una concesion vigente; vacio si no existe, ya expiro o fue revocada (fail-closed). */
    public Optional<Concesion> resolver(String tokenOpaco) {
        return registro.resolver(tokenOpaco)
                .filter(c -> c.expiraEn().isAfter(clock.instant()))
                .filter(c -> !estaRevocada(c));
    }

    public void revocar(String tokenOpaco) {
        registro.revocar(tokenOpaco);
    }

    private boolean estaRevocada(Concesion c) {
        return revocado(c.empresa(), c.usuarioFinal(), c.emitidaEn());
    }

    /** Kill switch (GO-18): lo emitido en o antes del corte de su empresa o usuario ya no vale. */
    public boolean revocado(String empresa, String usuarioFinal, Instant emitidoEn) {
        return revocadaRespecto(emitidoEn, revocaciones.revocadoEmpresa(empresa))
                || revocadaRespecto(emitidoEn, revocaciones.revocadoUsuario(empresa, usuarioFinal));
    }

    private static boolean revocadaRespecto(Instant emitida, Optional<Instant> corte) {
        return corte.map(r -> !emitida.isAfter(r)).orElse(false);
    }

    private static String nuevoTokenOpaco() {
        byte[] b = new byte[32]; // 256 bits
        RNG.nextBytes(b);
        return B64.encodeToString(b);
    }
}
