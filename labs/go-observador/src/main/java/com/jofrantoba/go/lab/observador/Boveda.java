package com.jofrantoba.go.lab.observador;

import com.jofrantoba.go.adaptador.openbao.ProveedorCredencialOpenBao;
import com.jofrantoba.go.adaptador.openbao.RevocadorCredencialOpenBao;
import com.jofrantoba.go.adaptador.transporte.BordeOpenBao;
import com.jofrantoba.go.adaptador.transporte.ModoTransporte;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;

/** Acceso a OpenBao con los adaptadores de GO. En el laboratorio va sin TLS; el SDK ya lo soporta. */
final class Boveda {
    private static final Duration TOPE = Duration.ofSeconds(2);

    private Boveda() { }

    /** Se lee en cada uso: el testigo puede renovarse sin reiniciar el proceso. */
    private static String testigo() {
        try {
            return Files.readString(Path.of(Comun.env("BAO_TOKEN_FILE", "/secretos/token"))).strip();
        } catch (IOException e) {
            throw new UncheckedIOException("sin testigo de OpenBao", e);
        }
    }

    static ProveedorCredencialOpenBao proveedor() {
        return BordeOpenBao.crear(Comun.env("BAO_HOST", "openbao"), 8200, testigo(), ModoTransporte.PLANO, null, TOPE);
    }

    static RevocadorCredencialOpenBao revocador() {
        return new RevocadorCredencialOpenBao("http://" + Comun.env("BAO_HOST", "openbao") + ":8200", testigo(),
                BordeOpenBao.clienteHttp(ModoTransporte.PLANO, null), TOPE);
    }

    /** Hora de cambiar de credencial: 70 % de su vigencia, igual que el pool de GO. */
    static Instant relevo(CredencialEfimera c) {
        Instant ahora = Instant.now();
        return ahora.plusMillis(Duration.between(ahora, c.expiraEn()).toMillis() * 7 / 10);
    }

    /** Conexiones a la BD del plano de control. La credencial se reutiliza hasta su relevo. */
    static final class Plano {
        private final String ref;
        private CredencialEfimera cred;
        private Instant relevo;

        Plano(String ref) {
            this.ref = ref;
        }

        synchronized boolean vencida() {
            return cred == null || Instant.now().isAfter(relevo);
        }

        synchronized Connection abrir() throws SQLException {
            if (vencida()) {
                cred = proveedor().obtener(new Descriptor("plano", "plano", ref, "POSTGRESQL", "", 0, "", "", ref));
                relevo = relevo(cred);
            }
            try {
                return DriverManager.getConnection(com.jofrantoba.go.lab.observador.Plano.BD, cred.usuario(), new String(cred.secreto()));
            } catch (SQLException e) {
                if ("28P01".equals(e.getSQLState()) || "28000".equals(e.getSQLState())) {
                    cred = null; // revocada: la proxima vez se pide otra
                }
                throw e;
            }
        }
    }
}
