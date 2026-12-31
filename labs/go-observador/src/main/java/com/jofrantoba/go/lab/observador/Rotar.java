package com.jofrantoba.go.lab.observador;

import com.jofrantoba.go.adaptador.rotacion.TerminadorSesionesJdbc;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.cp.proceso.RotarCredenciales;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.Optional;

/** Rota con la operacion de GO las credenciales de una fuente. Uso: Rotar empresa fuente host segundos (0 = emergencia). */
public final class Rotar {
    public static void main(String[] a) {
        String rol = "cdc-" + a[1];
        Descriptor d = new Descriptor(rol, a[0], rol, "POSTGRESQL", a[2], 5432, "banco", "SET_ROLE", "");
        var op = new RotarCredenciales(AccesoGo.registro(), (e, r) -> Optional.of(d), Boveda.revocador(),
                new TerminadorSesionesJdbc(x -> DriverManager.getConnection(Comun.jdbc(x.host()), "postgres", "")), null, null);
        long t = System.nanoTime();
        int s = Integer.parseInt(a[3]);
        var r = s == 0 ? op.rotarEmergencia(a[0], rol) : op.rotar(a[0], rol, Duration.ofSeconds(s));
        System.out.println((r.completa() ? "PASS  " : "FAIL  ") + "rotacion " + (s == 0 ? "de emergencia" : "ordenada") + " de " + a[1]
                + " en " + (System.nanoTime() - t) / 1_000_000 + " ms: " + r);
        System.exit(r.completa() ? 0 : 1);
    }

    private Rotar() { }
}
