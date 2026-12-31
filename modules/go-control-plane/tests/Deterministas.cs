using System;
using System.Collections.Generic;
using System.Data.Common;
using System.Linq;
using System.Text;
using System.Threading;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Adaptador;
using Jofrantoba.Go.ControlPlane.Proceso;
using Xunit;

namespace Jofrantoba.Go.ControlPlane.Tests
{
    internal static class Lab
    {
        // Llaves de LABORATORIO de 32 bytes (AES-256 / HMAC). No son secretos (paridad con Java).
        public static readonly byte[] KIndex = Encoding.UTF8.GetBytes("indice-lab-32-bytes-xxxxxxxxxxxx");
        public static readonly byte[] KSeal = Encoding.UTF8.GetBytes("sello-lab-32-bytes-aes256-xxxxxx");
        public static readonly byte[] KAudit = Encoding.UTF8.GetBytes("clave-cadena-lab-32-bytes-xxxxxx");

        public static Concesion Concesion(string empresa, string rol, string usuarioFinal)
        {
            var ahora = DateTimeOffset.UtcNow;
            return new Concesion("c-1", empresa, rol, usuarioFinal, ahora, ahora.AddSeconds(900));
        }

        public static Descriptor DescriptorPg(string empresa, string rol) => new(
            "desc-1", empresa, rol, "POSTGRESQL", "pg-host", 5432, "appdb", "SET_ROLE",
            "openbao:database/creds/rol-empresa-a");
    }

    internal sealed class RepoFake : IRepositorioDescriptor
    {
        private readonly Func<string, string, Descriptor?> _f;
        public RepoFake(Func<string, string, Descriptor?> f) { _f = f; }
        public Descriptor? Buscar(string empresa, string rol) => _f(empresa, rol);
    }

    internal sealed class ProveedorFake : IProveedorCredencial
    {
        public CredencialEfimera? Ultima;
        public CredencialEfimera Obtener(Descriptor d)
        {
            Ultima = new CredencialEfimera("v-token-din", "efimera123".ToCharArray(),
                "lease-1", DateTimeOffset.UtcNow.AddSeconds(900));
            return Ultima;
        }
    }

    /// <summary>S1 · EmitirConcesion — sobre adaptador cifrado en memoria.</summary>
    public class ProcesoConcesionTests
    {
        private static ProcesoConcesion Servicio(RegistroConcesionCifradoEnMemoria reg) => new(reg);

        [Fact]
        public void Emite_y_resuelve_concesion()
        {
            var reg = new RegistroConcesionCifradoEnMemoria(Lab.KIndex, Lab.KSeal);
            var svc = Servicio(reg);

            ResultadoEmision r = svc.Emitir("empresa-a", "lectura", "ana@empresa-a", TimeSpan.FromMinutes(15));
            Assert.NotNull(r.TokenOpaco);
            Assert.True(r.TokenOpaco.Length >= 43, "token >= 256 bits en base64url");

            Concesion? c = svc.Resolver(r.TokenOpaco);
            Assert.NotNull(c);
            Assert.Equal("ana@empresa-a", c!.UsuarioFinal);
            Assert.Equal("empresa-a", c.Empresa);
            Assert.Equal("lectura", c.Rol);
        }

        [Fact]
        public void Token_no_es_la_llave_y_nada_se_guarda_en_claro()
        {
            var reg = new RegistroConcesionCifradoEnMemoria(Lab.KIndex, Lab.KSeal);
            var svc = Servicio(reg);

            ResultadoEmision r = svc.Emitir("empresa-a", "lectura", "ana@empresa-a", TimeSpan.FromMinutes(15));
            Assert.False(reg.AlgunBlobContieneTexto("ana@empresa-a"), "usuario final no debe estar en claro");
            Assert.False(reg.AlgunBlobContieneTexto(r.TokenOpaco), "el token no debe estar en claro");
        }

        [Fact]
        public void Token_desconocido_no_resuelve()
        {
            var reg = new RegistroConcesionCifradoEnMemoria(Lab.KIndex, Lab.KSeal);
            var svc = Servicio(reg);
            svc.Emitir("empresa-a", "lectura", "ana", TimeSpan.FromMinutes(15));
            Assert.Null(svc.Resolver("token-inventado"));
        }

        [Fact]
        public void Revocacion_corta_el_acceso()
        {
            var reg = new RegistroConcesionCifradoEnMemoria(Lab.KIndex, Lab.KSeal);
            var svc = Servicio(reg);

            ResultadoEmision r = svc.Emitir("empresa-a", "lectura", "ana", TimeSpan.FromMinutes(15));
            Assert.NotNull(svc.Resolver(r.TokenOpaco));
            svc.Revocar(r.TokenOpaco);
            Assert.Null(svc.Resolver(r.TokenOpaco));
        }

        [Fact]
        public void Concesion_expirada_falla_cerrado()
        {
            var reg = new RegistroConcesionCifradoEnMemoria(Lab.KIndex, Lab.KSeal);
            var svc = Servicio(reg);

            ResultadoEmision r = svc.Emitir("empresa-a", "lectura", "ana", TimeSpan.FromMilliseconds(300));
            Assert.NotNull(svc.Resolver(r.TokenOpaco));
            Thread.Sleep(500);
            Assert.Null(svc.Resolver(r.TokenOpaco)); // fail-closed al expirar el TTL
        }
    }

    /// <summary>S2 · ResolverDatasource — caso de uso + adaptador con fakes fieles.</summary>
    public class ResolverDatasourceTests
    {
        private sealed class AbridorFake
        {
            public string? UrlVisto, UsuarioVisto, SecretoVisto;
            public DbConnection Abrir(string url, string usuario, char[] secreto)
            {
                UrlVisto = url;
                UsuarioVisto = usuario;
                SecretoVisto = new string(secreto); // snapshot antes de que se borre
                return new ConexionCaptura();
            }
        }

        private static FuenteDatosMultiTenantJdbc Fuente(IRepositorioDescriptor repo, IProveedorCredencial prov, AbridorConexion ab)
            => new(new ProcesoDatasource(repo, prov), ab);

        [Fact]
        public void Resuelve_descriptor_y_credencial()
        {
            var svc = new ProcesoDatasource(new RepoFake((e, r) => Lab.DescriptorPg(e, r)), new ProveedorFake());
            PlanConexion plan = svc.Resolver("empresa-a", "lectura");
            Assert.Equal("jdbc:postgresql://pg-host:5432/appdb", plan.JdbcUrl());
            Assert.Equal("v-token-din", plan.Credencial.Usuario);
            Assert.Equal("empresa-a", plan.ClavePool().Empresa);
        }

        [Fact]
        public void Abre_con_credencial_dinamica_no_del_llamador()
        {
            var prov = new ProveedorFake();
            var ab = new AbridorFake();
            DbConnection c = Fuente(new RepoFake((e, r) => Lab.DescriptorPg(e, r)), prov, ab.Abrir)
                .GetConnection(Lab.Concesion("empresa-a", "lectura", "ana@empresa-a"));

            Assert.NotNull(c);
            Assert.Equal("jdbc:postgresql://pg-host:5432/appdb", ab.UrlVisto);
            Assert.Equal("v-token-din", ab.UsuarioVisto);   // credencial del proveedor...
            Assert.Equal("efimera123", ab.SecretoVisto);    // ...no una del llamador
        }

        [Fact]
        public void Borra_el_secreto_tras_abrir()
        {
            var prov = new ProveedorFake();
            var ab = new AbridorFake();
            Fuente(new RepoFake((e, r) => Lab.DescriptorPg(e, r)), prov, ab.Abrir)
                .GetConnection(Lab.Concesion("empresa-a", "lectura", "ana"));
            // tras abrir, el secreto efimero quedo en ceros (Limpiar()).
            Assert.Equal(new char[10], prov.Ultima!.Secreto);
        }

        [Fact]
        public void Rechaza_credenciales_del_llamador_GO08()
        {
            var f = new FuenteDatosMultiTenantJdbc(
                new ProcesoDatasource(new RepoFake((e, r) => Lab.DescriptorPg(e, r)), new ProveedorFake()),
                new AbridorFake().Abrir);
            Assert.Throws<NotSupportedException>(() => f.GetConnection("usuario", "clave"));
        }

        [Fact]
        public void Sin_descriptor_falla()
        {
            var f = Fuente(new RepoFake((e, r) => null), new ProveedorFake(), new AbridorFake().Abrir);
            Assert.Throws<DescriptorNoEncontradoException>(
                () => f.GetConnection(Lab.Concesion("empresa-x", "rol-y", "ana")));
        }
    }

    /// <summary>S4 · PublicarAuditoria — cadena encadenada por HMAC, tamper-evident.</summary>
    public class PublicarAuditoriaTests
    {
        [Fact]
        public void Encadena_eventos_y_la_cadena_verifica()
        {
            var pub = new PublicadorAuditoriaEnMemoria();
            var svc = new ProcesoAuditoria(pub, Lab.KAudit);

            EventoAuditoria e1 = svc.Registrar("empresa-a", "ana", "SELECT", "t_demo");
            EventoAuditoria e2 = svc.Registrar("empresa-a", "ana", "SELECT", "t_demo");
            EventoAuditoria e3 = svc.Registrar("empresa-a", "ana", "UPDATE", "t_demo");

            Assert.Equal(ProcesoAuditoria.Genesis, e1.HashPrevio);  // genesis
            Assert.Equal(e1.Hash, e2.HashPrevio);                    // enlace
            Assert.Equal(e2.Hash, e3.HashPrevio);
            Assert.Equal("ana", e3.UsuarioFinal);                    // atribucion
            Assert.True(ProcesoAuditoria.VerificarCadena(Lab.KAudit, pub.Eventos()));
        }

        [Fact]
        public void Manipular_un_evento_rompe_la_cadena()
        {
            var pub = new PublicadorAuditoriaEnMemoria();
            var svc = new ProcesoAuditoria(pub, Lab.KAudit);
            svc.Registrar("empresa-a", "ana", "SELECT", "t_demo");
            EventoAuditoria e2 = svc.Registrar("empresa-a", "ana", "SELECT", "t_demo");
            svc.Registrar("empresa-a", "ana", "UPDATE", "t_demo");

            var manipulada = pub.Eventos().ToList();
            manipulada[1] = new EventoAuditoria(e2.IdEvento, e2.Empresa, e2.UsuarioFinal,
                "DELETE", e2.Recurso, e2.En, e2.HashPrevio, e2.Hash);

            Assert.False(ProcesoAuditoria.VerificarCadena(Lab.KAudit, manipulada), "manipulacion detectada");
        }

        [Fact]
        public void Reordenar_rompe_el_enlace()
        {
            var pub = new PublicadorAuditoriaEnMemoria();
            var svc = new ProcesoAuditoria(pub, Lab.KAudit);
            svc.Registrar("empresa-a", "ana", "SELECT", "t_demo");
            svc.Registrar("empresa-a", "ana", "UPDATE", "t_demo");

            var reordenada = pub.Eventos().Reverse().ToList();
            Assert.False(ProcesoAuditoria.VerificarCadena(Lab.KAudit, reordenada), "enlace roto por reorden");
        }

        [Fact]
        public void Clave_distinta_no_verifica()
        {
            var pub = new PublicadorAuditoriaEnMemoria();
            var svc = new ProcesoAuditoria(pub, Lab.KAudit);
            svc.Registrar("empresa-a", "ana", "SELECT", "t_demo");

            byte[] otra = Encoding.UTF8.GetBytes("clave-distinta-de-32-bytes-xxxxx");
            Assert.False(ProcesoAuditoria.VerificarCadena(otra, pub.Eventos()));
        }
    }

    /// <summary>T3 · AutorizarOperacion — decisor en Process, default-deny, negacion auditada.</summary>
    public class AutorizarOperacionTests
    {
        private static Concesion Concesion(string rol, string usuario)
        {
            var ahora = DateTimeOffset.UtcNow;
            return new Concesion("c-1", "empresa-a", rol, usuario, ahora, ahora.AddSeconds(900));
        }

        private static RepositorioPoliticaEnMemoria DosRoles() => new RepositorioPoliticaEnMemoria()
            .Define("empresa-a", "lectura", "SELECT")
            .Define("empresa-a", "escritura", "SELECT", "INSERT", "UPDATE", "DELETE");

        [Fact]
        public void Segundo_rol_tiene_permisos_distintos()
        {
            var autz = new AutorizarOperacion(DosRoles());
            Assert.True(autz.Permite(Concesion("lectura", "ana"), "SELECT"));
            Assert.False(autz.Permite(Concesion("lectura", "ana"), "UPDATE"), "lectura no escribe");
            Assert.True(autz.Permite(Concesion("escritura", "bruno"), "UPDATE"), "escritura si");
            Assert.True(autz.Permite(Concesion("escritura", "bruno"), "SELECT"));
        }

        [Fact]
        public void Rol_sin_politica_deniega_por_defecto()
        {
            var autz = new AutorizarOperacion(DosRoles());
            Assert.False(autz.Permite(Concesion("fantasma", "ana"), "SELECT"), "default-deny");
        }

        [Fact]
        public void Negacion_queda_auditada()
        {
            var pub = new PublicadorAuditoriaEnMemoria();
            var autz = new AutorizarOperacion(DosRoles(), new ProcesoAuditoria(pub, Lab.KAudit));
            autz.Permite(Concesion("lectura", "ana"), "DELETE");

            Assert.Single(pub.Eventos());
            Assert.Equal("ACCESO_DENEGADO:DELETE", pub.Eventos()[0].Accion);
            Assert.Equal("ana", pub.Eventos()[0].UsuarioFinal);
        }

        [Fact]
        public void Permitido_no_audita_negacion()
        {
            var pub = new PublicadorAuditoriaEnMemoria();
            var autz = new AutorizarOperacion(DosRoles(), new ProcesoAuditoria(pub, Lab.KAudit));
            autz.Permite(Concesion("lectura", "ana"), "SELECT");
            Assert.Empty(pub.Eventos());
        }

        [Fact]
        public void Exigir_lanza_si_denegado()
        {
            var autz = new AutorizarOperacion(DosRoles());
            Assert.Throws<AccesoDenegadoException>(() => autz.Exigir(Concesion("lectura", "ana"), "DELETE"));
        }
    }

    /// <summary>T1 · RevocarAcceso — kill switch por usuario/empresa (epoca), fail-closed y auditado.</summary>
    public class RevocarAccesoTests
    {
        private readonly DateTimeOffset _t0 = DateTimeOffset.UtcNow;

        private static ProcesoConcesion EmisorEn(RegistroConcesionCifradoEnMemoria reg, ListaRevocacionEnMemoria revoc, DateTimeOffset t)
            => new(reg, revoc, () => t);

        [Fact]
        public void Revocar_usuario_corta_solo_sus_concesiones()
        {
            var reg = new RegistroConcesionCifradoEnMemoria(Lab.KIndex, Lab.KSeal);
            var revoc = new ListaRevocacionEnMemoria();

            ResultadoEmision ana = EmisorEn(reg, revoc, _t0).Emitir("empresa-a", "lectura", "ana", TimeSpan.FromMinutes(30));
            ResultadoEmision bruno = EmisorEn(reg, revoc, _t0).Emitir("empresa-a", "lectura", "bruno", TimeSpan.FromMinutes(30));

            var resolvedor = new ProcesoConcesion(reg, revoc); // reloj real
            Assert.NotNull(resolvedor.Resolver(ana.TokenOpaco));

            new RevocarAcceso(revoc, null, () => _t0.AddSeconds(1)).RevocarUsuario("empresa-a", "ana");

            Assert.Null(resolvedor.Resolver(ana.TokenOpaco));       // ana revocada
            Assert.NotNull(resolvedor.Resolver(bruno.TokenOpaco));  // bruno intacto
        }

        [Fact]
        public void Revocar_empresa_corta_todas()
        {
            var reg = new RegistroConcesionCifradoEnMemoria(Lab.KIndex, Lab.KSeal);
            var revoc = new ListaRevocacionEnMemoria();

            ResultadoEmision ana = EmisorEn(reg, revoc, _t0).Emitir("empresa-a", "lectura", "ana", TimeSpan.FromMinutes(30));
            ResultadoEmision bruno = EmisorEn(reg, revoc, _t0).Emitir("empresa-a", "lectura", "bruno", TimeSpan.FromMinutes(30));

            new RevocarAcceso(revoc, null, () => _t0.AddSeconds(1)).RevocarEmpresa("empresa-a");

            var resolvedor = new ProcesoConcesion(reg, revoc);
            Assert.Null(resolvedor.Resolver(ana.TokenOpaco));
            Assert.Null(resolvedor.Resolver(bruno.TokenOpaco));
        }

        [Fact]
        public void Concesion_emitida_despues_de_revocar_sigue_viva()
        {
            var reg = new RegistroConcesionCifradoEnMemoria(Lab.KIndex, Lab.KSeal);
            var revoc = new ListaRevocacionEnMemoria();

            new RevocarAcceso(revoc, null, () => _t0).RevocarUsuario("empresa-a", "ana");

            // Emitida DESPUES del corte -> no revocada (semantica de epoca).
            ResultadoEmision nueva = EmisorEn(reg, revoc, _t0.AddSeconds(60))
                .Emitir("empresa-a", "lectura", "ana", TimeSpan.FromMinutes(30));

            Assert.NotNull(new ProcesoConcesion(reg, revoc).Resolver(nueva.TokenOpaco));
        }

        [Fact]
        public void Revocacion_queda_auditada()
        {
            var revoc = new ListaRevocacionEnMemoria();
            var pub = new PublicadorAuditoriaEnMemoria();
            var auditoria = new ProcesoAuditoria(pub, Lab.KAudit);

            new RevocarAcceso(revoc, auditoria).RevocarUsuario("empresa-a", "ana");

            Assert.Single(pub.Eventos());
            EventoAuditoria ev = pub.Eventos()[0];
            Assert.Equal("REVOCAR_USUARIO", ev.Accion);
            Assert.Equal("ana", ev.UsuarioFinal);
            Assert.False(string.IsNullOrWhiteSpace(ev.Hash));
        }
    }

    /// <summary>S3/M1/N1 · PropagarIdentidad por motor — parametrizada, fail-closed, cableada en la fuente.</summary>
    public class PropagarIdentidadTests
    {
        private static Concesion Concesion(string usuarioFinal) => Lab.Concesion("empresa-a", "lectura", usuarioFinal);

        [Fact]
        public void Postgres_aplica_identidad_parametrizada_sin_concatenar()
        {
            var prop = new PropagadorIdentidadPostgres();
            var cap = new ConexionCaptura();
            prop.Aplicar(cap, Concesion("ana@empresa-a"));

            Assert.Single(cap.SqlsPreparados);
            Assert.Equal("select set_config(@guc, @val, false)", cap.SqlsPreparados[0]);
            Assert.Equal("go.usuario_final", cap.Parametros["guc"]);
            Assert.Equal("ana@empresa-a", cap.Parametros["val"]);
            Assert.Contains("select set_config(@guc, @val, false)", cap.Ejecutados);
        }

        [Fact]
        public void Postgres_identidad_maliciosa_es_dato_no_sql()
        {
            var prop = new PropagadorIdentidadPostgres();
            var cap = new ConexionCaptura();
            string malicioso = "x'; drop table t; --";
            prop.Aplicar(cap, Concesion(malicioso));

            Assert.Equal("select set_config(@guc, @val, false)", cap.SqlsPreparados[0]);
            Assert.DoesNotContain("drop", cap.SqlsPreparados[0].ToLowerInvariant());
            Assert.Equal(malicioso, cap.Parametros["val"]);
        }

        [Fact]
        public void Postgres_identidad_vacia_falla_cerrado()
        {
            var prop = new PropagadorIdentidadPostgres();
            Assert.Throws<ArgumentException>(() => prop.Aplicar(new ConexionCaptura(), Concesion("  ")));
        }

        [Fact]
        public void Postgres_revertir_limpia_el_guc()
        {
            var prop = new PropagadorIdentidadPostgres();
            var cap = new ConexionCaptura();
            prop.Revertir(cap);
            Assert.Contains("RESET ALL", cap.SqlsPreparados[0]); // incluye go.usuario_final
            Assert.Equal("COMMIT", cap.Ejecutados[^1]);
        }

        [Fact]
        public void La_fuente_de_datos_propaga_al_abrir()
        {
            var cap = new ConexionCaptura();
            var svc = new ProcesoDatasource(
                new RepoFake((e, r) => Lab.DescriptorPg(e, r)),
                new ProveedorFake());
            var fuente = new FuenteDatosMultiTenantJdbc(svc, (url, user, secreto) => cap, new PropagadorIdentidadPostgres());

            fuente.GetConnection(Concesion("ana@empresa-a"));

            Assert.Contains(cap.Ejecutados, s => s.Contains("set_config"));
            Assert.Equal("ana@empresa-a", cap.Parametros["val"]);
        }

        [Fact]
        public void Mysql_aplica_en_variable_de_sesion_parametrizada()
        {
            var cap = new ConexionCaptura();
            new PropagadorIdentidadMysql().Aplicar(cap, Concesion("ana@empresa-a"));
            Assert.Equal("SET @go_usuario_final = @val", cap.SqlsPreparados[0]);
            Assert.Equal("ana@empresa-a", cap.Parametros["val"]);
        }

        [Fact]
        public void Mysql_revertir_limpia_la_variable()
        {
            var cap = new ConexionCaptura();
            new PropagadorIdentidadMysql().Revertir(cap);
            Assert.Equal(new[] { "ROLLBACK", "SET @go_usuario_final = NULL" }, cap.SqlsPreparados); // sin MySqlConnector
        }

        [Fact]
        public void SqlServer_aplica_en_session_context_parametrizada()
        {
            var cap = new ConexionCaptura();
            new PropagadorIdentidadSqlServer().Aplicar(cap, Concesion("ana@empresa-a"));
            Assert.Equal("EXEC sp_set_session_context @key = N'go_usuario_final', @value = @val", cap.SqlsPreparados[0]);
            Assert.Equal("ana@empresa-a", cap.Parametros["val"]);
        }

        [Fact]
        public void SqlServer_revertir_limpia_el_contexto()
        {
            var cap = new ConexionCaptura();
            new PropagadorIdentidadSqlServer().Revertir(cap);
            Assert.Contains("EXEC sp_set_session_context @key = N'go_usuario_final', @value = NULL", cap.SqlsPreparados[0]);
        }

        [Fact]
        public void Oracle_aplica_en_client_identifier_parametrizada()
        {
            var cap = new ConexionCaptura();
            new PropagadorIdentidadOracle().Aplicar(cap, Concesion("ana@empresa-a"));
            Assert.Equal("BEGIN DBMS_SESSION.SET_IDENTIFIER(:id); END;", cap.SqlsPreparados[0]);
            Assert.Equal("ana@empresa-a", cap.Parametros["id"]);
        }

        [Fact]
        public void Oracle_identidad_maliciosa_es_dato_no_sql()
        {
            var cap = new ConexionCaptura();
            string malicioso = "x'; drop table t; --";
            new PropagadorIdentidadOracle().Aplicar(cap, Concesion(malicioso));
            Assert.DoesNotContain("drop", cap.SqlsPreparados[0].ToLowerInvariant());
            Assert.Equal(malicioso, cap.Parametros["id"]);
        }

        [Fact]
        public void Oracle_revertir_limpia_el_client_identifier()
        {
            var cap = new ConexionCaptura();
            new PropagadorIdentidadOracle().Revertir(cap);
            Assert.Contains("DBMS_SESSION.CLEAR_IDENTIFIER()", cap.SqlsPreparados[0]);
        }

        [Theory]
        [InlineData("  ")]
        [InlineData("")]
        public void Todos_los_motores_fallan_cerrado_ante_identidad_vacia(string vacio)
        {
            Assert.Throws<ArgumentException>(() => new PropagadorIdentidadMysql().Aplicar(new ConexionCaptura(), Concesion(vacio)));
            Assert.Throws<ArgumentException>(() => new PropagadorIdentidadSqlServer().Aplicar(new ConexionCaptura(), Concesion(vacio)));
            Assert.Throws<ArgumentException>(() => new PropagadorIdentidadOracle().Aplicar(new ConexionCaptura(), Concesion(vacio)));
        }
    }

    /// <summary>Tracer bullet: cose el flujo rector S1->S4 con dobles, sin infraestructura.</summary>
    public class FlujoRectorE2ETests
    {
        [Fact]
        public void Flujo_rector_extremo_a_extremo()
        {
            var registro = new RegistroConcesionCifradoEnMemoria(Lab.KIndex, Lab.KSeal);
            var concesiones = new ProcesoConcesion(registro);

            Descriptor d = Lab.DescriptorPg("empresa-a", "lectura");
            var datasource = new ProcesoDatasource(
                new RepoFake((e, r) => d),
                new ProveedorFake());
            var cap = new ConexionCaptura();
            var fuente = new FuenteDatosMultiTenantJdbc(datasource, (url, user, secreto) => cap, new PropagadorIdentidadPostgres());

            var pubAuditoria = new PublicadorAuditoriaEnMemoria();
            var auditoria = new ProcesoAuditoria(pubAuditoria, Lab.KAudit);

            // S1: la app obtiene una concesion (token opaco)
            ResultadoEmision emision = concesiones.Emitir("empresa-a", "lectura", "ana@empresa-a", TimeSpan.FromMinutes(15));
            string token = emision.TokenOpaco;
            Assert.NotNull(token);

            // La app presenta SOLO el token; GO resuelve la concesion
            Concesion c = concesiones.Resolver(token)!;
            Assert.Equal("ana@empresa-a", c.UsuarioFinal);

            // S2+S3: conexion sin credenciales de la app, con identidad propagada
            DbConnection conn = fuente.GetConnection(c);
            Assert.NotNull(conn);
            Assert.Contains(cap.Ejecutados, s => s.Contains("set_config"));
            Assert.Equal("ana@empresa-a", cap.Parametros["val"]);

            // S4: auditoria atribuida y encadenada
            auditoria.Registrar(c.Empresa, c.UsuarioFinal, "GET_CONNECTION", "appdb");
            auditoria.Registrar(c.Empresa, c.UsuarioFinal, "SELECT", "t_demo");
            Assert.Equal("ana@empresa-a", pubAuditoria.Eventos()[0].UsuarioFinal);
            Assert.True(ProcesoAuditoria.VerificarCadena(Lab.KAudit, pubAuditoria.Eventos()));

            // Invariantes de seguridad: la app nunca aporto usuario/clave; el token no es la llave ni va en claro
            Assert.False(registro.AlgunBlobContieneTexto("ana@empresa-a"));
            Assert.False(registro.AlgunBlobContieneTexto(token));
        }
    }

    /// <summary>G4 · Resiliencia fail-closed: si la infra del plano de control falla, nunca concede.</summary>
    public class ResilienciaFailClosedTests
    {
        private static bool ConcedeAcceso(ProcesoConcesion proceso, string token)
        {
            try { return proceso.Resolver(token) is not null; }
            catch (Exception) { return false; } // fail-closed: el fallo de infra NO concede
        }

        private sealed class RegistroCaido : IRegistroConcesion
        {
            public void Guardar(Concesion c, string token, TimeSpan ttl) => throw new Exception("Valkey no disponible");
            public Concesion? Resolver(string token) => throw new Exception("Valkey no disponible");
            public void Revocar(string token) => throw new Exception("Valkey no disponible");
        }

        private sealed class RevocacionCaida : IListaRevocacion
        {
            public void RevocarEmpresa(string empresa, DateTimeOffset cuando) { }
            public void RevocarUsuario(string empresa, string usuarioFinal, DateTimeOffset cuando) { }
            public DateTimeOffset? RevocadoEmpresa(string empresa) => throw new Exception("OpenBao/lista no disponible");
            public DateTimeOffset? RevocadoUsuario(string empresa, string usuarioFinal) => throw new Exception("OpenBao/lista no disponible");
        }

        [Fact]
        public void Control_positivo_infra_sana_si_concede()
        {
            var reg = new RegistroConcesionCifradoEnMemoria(Lab.KIndex, Lab.KSeal);
            var proceso = new ProcesoConcesion(reg);
            ResultadoEmision r = proceso.Emitir("empresa-a", "lectura", "ana", TimeSpan.FromMinutes(30));
            Assert.True(ConcedeAcceso(proceso, r.TokenOpaco), "con infra sana debe conceder");
        }

        [Fact]
        public void Registro_caido_no_concede()
        {
            var proceso = new ProcesoConcesion(new RegistroCaido());
            Assert.False(ConcedeAcceso(proceso, "cualquier-token"), "registro caido -> fail-closed");
        }

        [Fact]
        public void Lista_de_revocacion_caida_no_concede()
        {
            var reg = new RegistroConcesionCifradoEnMemoria(Lab.KIndex, Lab.KSeal);
            var proceso = new ProcesoConcesion(reg, new RevocacionCaida());
            ResultadoEmision r = proceso.Emitir("empresa-a", "lectura", "ana", TimeSpan.FromMinutes(30));
            Assert.False(ConcedeAcceso(proceso, r.TokenOpaco), "no se puede comprobar la revocacion -> fail-closed");
        }
    }
}
