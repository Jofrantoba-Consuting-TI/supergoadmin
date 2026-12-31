package com.jofrantoba.go.cp;

import com.jofrantoba.go.contracts.dto.Concesion;
import com.jofrantoba.go.contracts.dto.CredencialEfimera;
import com.jofrantoba.go.contracts.dto.Descriptor;
import com.jofrantoba.go.contracts.puerto.FuenteDatosMultiTenant;
import com.jofrantoba.go.contracts.puerto.ProveedorCredencial;
import com.jofrantoba.go.contracts.puerto.RepositorioDescriptor;
import com.jofrantoba.go.cp.adaptador.AbridorConexion;
import com.jofrantoba.go.cp.adaptador.FuenteDatosMultiTenantJdbc;
import com.jofrantoba.go.cp.proceso.DescriptorNoEncontradoException;
import com.jofrantoba.go.cp.proceso.PlanConexion;
import com.jofrantoba.go.cp.proceso.ProcesoDatasource;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** S2 · ResolverDatasource — caso de uso + adaptador FuenteDatosMultiTenant con fakes fieles. */
class ResolverDatasourceTest {

    // --- Fakes fieles al contrato de los puertos ---

    private static Descriptor descriptorPg(String empresa, String rol) {
        return new Descriptor("desc-1", empresa, rol, "POSTGRESQL",
                "pg-host", 5432, "appdb", "SET_ROLE",
                "openbao:database/creds/rol-empresa-a");
    }

    private static Concesion concesion(String empresa, String rol, String usuarioFinal) {
        Instant ahora = Instant.now();
        return new Concesion("c-1", empresa, rol, usuarioFinal, ahora, ahora.plusSeconds(900));
    }

    /** Proveedor que emite una credencial efimera nueva y recuerda la ultima (para asertar). */
    private static final class ProveedorFake implements ProveedorCredencial {
        CredencialEfimera ultima;
        @Override public CredencialEfimera obtener(Descriptor d) {
            ultima = new CredencialEfimera("v-token-din", "efimera123".toCharArray(),
                    "lease-1", Instant.now().plusSeconds(900));
            return ultima;
        }
    }

    /** Abridor que no toca BD: anota con que credencial se abrio y devuelve una conexion doble. */
    private static final class AbridorFake implements AbridorConexion {
        String urlVisto, usuarioVisto, secretoVisto;
        @Override public Connection abrir(String url, String usuario, char[] secreto) {
            this.urlVisto = url;
            this.usuarioVisto = usuario;
            this.secretoVisto = new String(secreto); // snapshot antes de que se borre
            return (Connection) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class[]{Connection.class},
                    (p, m, a) -> m.getName().equals("isClosed") ? Boolean.FALSE : null);
        }
    }

    private FuenteDatosMultiTenant fuente(RepositorioDescriptor repo, ProveedorCredencial prov, AbridorConexion ab) {
        return new FuenteDatosMultiTenantJdbc(new ProcesoDatasource(repo, prov), ab);
    }

    @Test
    void resuelve_descriptor_y_credencial() {
        var svc = new ProcesoDatasource(
                (e, r) -> Optional.of(descriptorPg(e, r)), new ProveedorFake());
        PlanConexion plan = svc.resolver("empresa-a", "lectura");
        assertEquals("jdbc:postgresql://pg-host:5432/appdb", plan.jdbcUrl());
        assertEquals("v-token-din", plan.credencial().usuario());
        assertEquals("empresa-a", plan.clavePool().empresa());
    }

    @Test
    void abre_con_credencial_dinamica_no_del_llamador() {
        var prov = new ProveedorFake();
        var ab = new AbridorFake();
        Connection c = fuente((e, r) -> Optional.of(descriptorPg(e, r)), prov, ab)
                .getConnection(concesion("empresa-a", "lectura", "ana@empresa-a"));

        assertNotNull(c);
        assertEquals("jdbc:postgresql://pg-host:5432/appdb", ab.urlVisto);
        assertEquals("v-token-din", ab.usuarioVisto);   // credencial del proveedor...
        assertEquals("efimera123", ab.secretoVisto);    // ...no una del llamador
    }

    @Test
    void borra_el_secreto_tras_abrir() {
        var prov = new ProveedorFake();
        fuente((e, r) -> Optional.of(descriptorPg(e, r)), prov, new AbridorFake())
                .getConnection(concesion("empresa-a", "lectura", "ana"));
        // tras abrir, el secreto efimero quedo en ceros (limpiar()).
        assertArrayEquals(new char[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0}, prov.ultima.secreto());
    }

    @Test
    void rechaza_credenciales_del_llamador_GO08() {
        var f = new FuenteDatosMultiTenantJdbc(
                new ProcesoDatasource((e, r) -> Optional.of(descriptorPg(e, r)), new ProveedorFake()),
                new AbridorFake());
        assertThrows(UnsupportedOperationException.class,
                () -> f.getConnection("usuario", "clave")); // dos args = mal uso
    }

    @Test
    void sin_descriptor_falla() {
        var f = fuente((e, r) -> Optional.empty(), new ProveedorFake(), new AbridorFake());
        assertThrows(DescriptorNoEncontradoException.class,
                () -> f.getConnection(concesion("empresa-x", "rol-y", "ana")));
    }
}
