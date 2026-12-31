package com.jofrantoba.go.cp.proceso;

import com.jofrantoba.go.contracts.puerto.RegistroGeneracion;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/**
 * Política de rotación <b>programada</b>: ejecuta {@link RotarCredenciales} cada periodo. Con
 * varias réplicas del plano de control rota una sola, la que toma el turno.
 */
public final class ProgramadorRotacion implements AutoCloseable {

    private final RotarCredenciales rotacion;
    private final RegistroGeneracion registro;
    private final BiConsumer<ResultadoRotacion, RuntimeException> alTerminar;
    private final ScheduledExecutorService reloj = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "go-rotacion-programada");
        t.setDaemon(true);
        return t;
    });

    /** @param alTerminar recibe el acta, o la excepción si la rotación no pudo ejecutarse (alertar) */
    public ProgramadorRotacion(RotarCredenciales rotacion, RegistroGeneracion registro,
                               BiConsumer<ResultadoRotacion, RuntimeException> alTerminar) {
        this.rotacion = rotacion;
        this.registro = registro;
        this.alTerminar = alTerminar;
    }

    public void programar(String empresa, String rol, Duration periodo) {
        programar(rotacion, empresa, rol, periodo);
    }

    /** Como la anterior, para una fuente de la empresa. */
    public void programar(String empresa, String fuente, String rol, Duration periodo) {
        programar(rotacion.enFuente(fuente), empresa, rol, periodo);
    }

    private void programar(RotarCredenciales rotacion, String empresa, String rol, Duration periodo) {
        long ms = periodo.toMillis();
        if (ms < 1) {
            throw new IllegalArgumentException("el periodo de rotación debe ser positivo");
        }
        // El turno vence antes que el periodo: así no se salta el siguiente ciclo.
        Duration turno = Duration.ofMillis(Math.max(1, ms * 8 / 10));
        reloj.scheduleAtFixedRate(() -> ciclo(rotacion, empresa, rol, turno), ms, ms, TimeUnit.MILLISECONDS);
    }

    private void ciclo(RotarCredenciales rotacion, String empresa, String rol, Duration turno) {
        ResultadoRotacion acta = null;
        RuntimeException fallo = null;
        try {
            if (!registro.tomarTurno(empresa, rotacion.clave(rol), turno)) {
                return;
            }
            acta = rotacion.rotar(empresa, rol);
        } catch (RuntimeException e) {
            fallo = e; // un fallo no debe cancelar los ciclos siguientes
        }
        try {
            alTerminar.accept(acta, fallo);
        } catch (RuntimeException ignorada) {
            // el aviso es responsabilidad del host; no detiene la programación
        }
    }

    @Override
    public void close() {
        reloj.shutdown();
    }
}
