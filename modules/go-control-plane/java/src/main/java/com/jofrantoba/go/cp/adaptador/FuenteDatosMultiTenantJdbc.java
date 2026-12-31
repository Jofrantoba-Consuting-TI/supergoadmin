package com.jofrantoba.go.cp.adaptador;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.puerto.FuenteDatosMultiTenant;
import com.jofrantoba.go.contracts.puerto.PropagadorIdentidad;
import com.jofrantoba.go.cp.proceso.PlanConexion;
import com.jofrantoba.go.cp.proceso.ProcesoDatasource;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Adaptador Control-Out de {@link FuenteDatosMultiTenant}: obtiene una conexion ya
 * resuelta por GO (descriptor + credencial dinamica), con la credencial <b>efimera</b>
 * del proveedor — <b>nunca</b> del llamador (regla <b>GO-08</b>). El secreto se borra
 * en cuanto se abre la conexion. La identidad del usuario final se propaga en S3.
 */
public final class FuenteDatosMultiTenantJdbc implements FuenteDatosMultiTenant {

    /** Propagador neutro: no toca la conexion (para usos sin identidad de usuario final). */
    private static final PropagadorIdentidad SIN_PROPAGACION = new PropagadorIdentidad() {
        @Override public Connection aplicar(Connection c, Concesion concesion) { return c; }
        @Override public void revertir(Connection c) { }
    };

    private final ProcesoDatasource servicio;
    private final AbridorConexion abridor;
    private final PropagadorIdentidad propagador;

    public FuenteDatosMultiTenantJdbc(ProcesoDatasource servicio, AbridorConexion abridor) {
        this(servicio, abridor, SIN_PROPAGACION);
    }

    public FuenteDatosMultiTenantJdbc(ProcesoDatasource servicio, AbridorConexion abridor,
                                      PropagadorIdentidad propagador) {
        this.servicio = servicio;
        this.abridor = abridor;
        this.propagador = propagador;
    }

    @Override
    public Connection getConnection(Concesion concesion) {
        PlanConexion plan = servicio.resolver(concesion.empresa(), concesion.fuente(), concesion.rol());
        CredencialEfimera cred = plan.credencial();
        Connection c;
        try {
            // Se abre con la credencial DINAMICA (del proveedor), no con una del llamador.
            c = abridor.abrir(plan.jdbcUrl(), cred.usuario(), cred.secreto());
        } catch (SQLException e) {
            throw new ResolucionDatasourceException("no se pudo abrir la conexion", e);
        } finally {
            cred.limpiar(); // el secreto efimero no permanece en memoria
        }
        try {
            // S3: propaga la identidad del usuario final (de la concesion) para RLS (fail-closed).
            return propagador.paraMotor(plan.descriptor().motor()).aplicar(c, concesion);
        } catch (RuntimeException e) {
            cerrarSilencioso(c);
            throw e;
        }
    }

    private static void cerrarSilencioso(Connection c) {
        try {
            c.close();
        } catch (SQLException ignorado) {
            // se descarta: ya estamos propagando el fallo original
        }
    }

    /**
     * GO-08: GO <b>no</b> acepta usuario/clave del llamador. Esta sobrecarga existe
     * solo para interceptar el mal uso y fallar de forma explicita.
     */
    public Connection getConnection(String usuario, String clave) {
        throw new UnsupportedOperationException(
                "GO-08: GO no acepta usuario/clave; usa getConnection(empresa, rol, usuarioFinal)");
    }

    /** Falla al resolver u abrir la conexion. */
    public static final class ResolucionDatasourceException extends RuntimeException {
        public ResolucionDatasourceException(String msg, Throwable causa) {
            super(msg, causa);
        }
    }
}
