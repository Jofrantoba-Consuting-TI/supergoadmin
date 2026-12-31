using System;
using System.Collections.Generic;
using System.Data.Common;
using Jofrantoba.Go.Contracts.Dto;

namespace Jofrantoba.Go.Contracts.Puerto
{
    /// <summary>Almacen distribuido de concesiones (lo define Process; lo implementa Control-Out).</summary>
    public interface IRegistroConcesion
    {
        void Guardar(Concesion concesion, string tokenOpaco, TimeSpan ttl);
        Concesion? Resolver(string tokenOpaco);
        void Revocar(string tokenOpaco);
    }

    /// <summary>Resuelve el descriptor de conexion para una (empresa, fuente, rol).</summary>
    public interface IRepositorioDescriptor
    {
        /// <summary>En la fuente principal.</summary>
        Descriptor? Buscar(string empresa, string rol);

        /// <summary>Quien solo conoce la principal no tiene descriptor para las demas.</summary>
        Descriptor? Buscar(string empresa, string fuente, string rol) =>
            Fuentes.Validar(fuente) == Fuentes.Principal ? Buscar(empresa, rol) : null;
    }

    /// <summary>Entrega una credencial dinamica efimera para el descriptor dado (Vault/OpenBao).</summary>
    public interface IProveedorCredencial
    {
        CredencialEfimera Obtener(Descriptor descriptor);

        /// <summary>Por que no conviene en produccion; vacia = nada que objetar.</summary>
        IReadOnlyList<string> ProblemasProduccion() => Array.Empty<string>();
    }

    /// <summary>
    /// Propaga la identidad del usuario final (de la concesion) sobre una conexion abierta
    /// y la revierte al devolverla al pool (GO-10). Aplicar devuelve la conexion a usar.
    /// </summary>
    public interface IPropagadorIdentidad
    {
        DbConnection Aplicar(DbConnection conexion, Concesion concesion);
        /// <summary>
        /// Deja la sesion como al abrirla: sin transaccion, identidad ni otros restos de quien la uso. Si no
        /// puede, lanza, y la conexion se cierra en vez de volver al pool.
        /// </summary>
        void Revertir(DbConnection conexion);

        /// <summary>El propagador para un motor. Quien atiende uno solo se devuelve a si mismo.</summary>
        IPropagadorIdentidad ParaMotor(string motor) => this;
    }

    /// <summary>
    /// Obtiene una conexion ya resuelta por GO para una concesion (porta empresa/rol/usuario
    /// final). NUNCA acepta usuario/clave del llamador (GO-08).
    /// </summary>
    public interface IFuenteDatosMultiTenant
    {
        DbConnection GetConnection(Concesion concesion);

        /// <summary>
        /// Pasa a modo produccion: desde aqui rechaza las bases sin cifrar. Devuelve lo que le falta para usarse en
        /// produccion; vacio = nada.
        /// </summary>
        System.Collections.Generic.IReadOnlyList<string> ExigirProduccion() =>
            new[] { "la fuente de datos no declara si es apta para produccion" };
    }

    /// <summary>Conexion que se puede quitar a quien la esta usando, sin esperar a que la devuelva.</summary>
    public interface IConexionCortable
    {
        void Cortar();
    }

    /// <summary>Marca los adaptadores que viven en la memoria de un proceso: sirven para laboratorio y se rechazan en produccion.</summary>
    public interface ISoloPruebas { }

    /// <summary>Publica un evento de auditoria encadenado hacia el SIEM.</summary>
    public interface IPublicadorAuditoria
    {
        void Publicar(EventoAuditoria evento);
    }

    /// <summary>
    /// Kill switch (revocacion por usuario/empresa) por epoca: registra el instante de corte
    /// y lo expone; el decisor (emision vs corte) vive en Process. Propagacion inmediata (GO-18).
    /// </summary>
    public interface IListaRevocacion
    {
        void RevocarEmpresa(string empresa, DateTimeOffset cuando);
        void RevocarUsuario(string empresa, string usuarioFinal, DateTimeOffset cuando);
        DateTimeOffset? RevocadoEmpresa(string empresa);
        DateTimeOffset? RevocadoUsuario(string empresa, string usuarioFinal);
    }

    /// <summary>
    /// Fuente de la politica de autorizacion (operaciones permitidas por empresa/rol). Solo
    /// provee datos; la decision vive en Process. Default-deny.
    /// </summary>
    public interface IRepositorioPolitica
    {
        /// <param name="rol">El de su fuente: <c>lectura</c>, o <c>rrhh:lectura</c> fuera de la principal.</param>
        ISet<string> OperacionesPermitidas(string empresa, string rol);
    }

    /// <summary>Comprueba un token del IdP y extrae usuario, empresa y roles.</summary>
    public interface IVerificadorIdentidad
    {
        /// <exception cref="IdentidadRechazadaException">el token no es valido o le falta un dato</exception>
        IdentidadVerificada Verificar(string tokenIdp);
    }

    /// <summary>El token no se acepta. El mensaje no incluye el token.</summary>
    public sealed class IdentidadRechazadaException : Exception
    {
        public IdentidadRechazadaException(string msg, Exception? causa = null) : base(msg, causa) { }
    }

    /// <summary>Definiciones de pools administradas de forma central.</summary>
    public interface IRepositorioDefinicionPool : IRepositorioDescriptor
    {
        /// <summary>null si no existe o si el pool, la fuente o la empresa estan desactivados.</summary>
        DefinicionPool? Definicion(string empresa, string fuente, string rol);

        /// <summary>Conexiones abiertas que admite esa base sumando roles, servicios y replicas; null si no se definio.</summary>
        long? LimiteConexiones(string empresa, string fuente);

        /// <summary>Conexiones abiertas que admite ese servidor sumando todas las empresas; null si no se definio.</summary>
        long? LimiteServidor(string motor, string host, int puerto) => null;

        Descriptor? IRepositorioDescriptor.Buscar(string empresa, string rol) =>
            Definicion(empresa, Fuentes.Principal, rol)?.Descriptor;

        Descriptor? IRepositorioDescriptor.Buscar(string empresa, string fuente, string rol) =>
            Definicion(empresa, fuente, rol)?.Descriptor;
    }

    /// <summary>Pregunta al plano de control que puede usar <b>esta</b> aplicacion, identificada por el canal.</summary>
    public interface IClienteGobierno
    {
        /// <summary>
        /// Una respuesta por ambito, en el mismo orden; null = denegado. Si no se pudo preguntar, lanza: no equivale a
        /// una negativa.
        /// </summary>
        IReadOnlyList<Autorizacion?> Autorizar(IReadOnlyList<AmbitoAcceso> ambitos);
    }
}
