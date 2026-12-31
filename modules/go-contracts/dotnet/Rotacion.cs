using System;
using System.Collections.Generic;
using Jofrantoba.Go.Contracts.Dto;

namespace Jofrantoba.Go.Contracts.Dto
{
    /// <summary>
    /// Rastro de una credencial dinamica que respalda <b>una</b> conexion fisica abierta: permite
    /// saber, tras rotar, que queda vivo de generaciones anteriores. <b>Nunca</b> lleva el secreto.
    /// </summary>
    public sealed record CredencialEnUso(
        string Id,
        string Empresa,
        string Rol,          // dentro de su fuente: Fuentes.RolCalificado
        long Generacion,
        string Usuario,
        string LeaseId,      // vacio si la credencial es estatica (usuario compartido)
        string Replica,
        string Destino = "") // donde se abrio: Descriptor.Destino; vacio si no se sabe
    {
        /// <summary>Una credencial estatica la comparten varias generaciones: no se puede cortar.</summary>
        public bool Estatica => string.IsNullOrWhiteSpace(LeaseId);
    }
}

namespace Jofrantoba.Go.Contracts.Puerto
{
    /// <summary>
    /// Generacion vigente del pool por (empresa, rol) y credenciales en uso de cada una, compartidas
    /// por todas las replicas. El rol es el de su fuente (<see cref="Fuentes.RolCalificado"/>). Base de la rotacion <b>sin conexiones huerfanas</b>. Paridad con Java.
    /// </summary>
    public interface IRegistroGeneracion
    {
        /// <summary>Generacion vigente; 0 si nunca se roto.</summary>
        long Actual(string empresa, string rol);

        /// <summary>Abre una generacion nueva, estrictamente mayor que la anterior.</summary>
        long Avanzar(string empresa, string rol);

        /// <summary>
        /// Anota una credencial en uso, de forma <b>atomica</b> respecto de <see cref="Avanzar"/>:
        /// devuelve false (y no anota) si su generacion ya no es la vigente.
        /// </summary>
        bool Registrar(CredencialEnUso uso);

        /// <summary>Quita la anotacion: la conexion fisica ya se cerro. Idempotente.</summary>
        void Retirar(CredencialEnUso uso);

        /// <summary>Credenciales aun en uso de generaciones menores que la indicada.</summary>
        IReadOnlyList<CredencialEnUso> Anteriores(string empresa, string rol, long generacion);

        /// <summary>
        /// Ordena a las replicas cerrar ya, aunque esten en uso, las conexiones de generaciones menores
        /// que la indicada. Mientras no se ordene, esperan a que la aplicacion las devuelva.
        /// </summary>
        void ExigirCierre(string empresa, string rol, long generacion);

        /// <summary>Las generaciones menores que este valor deben cerrarse ya; 0 si nunca se ordeno.</summary>
        long CierreExigido(string empresa, string rol);

        /// <summary>Turno de rotacion programada: true para una sola replica por vigencia.</summary>
        bool TomarTurno(string empresa, string rol, TimeSpan vigencia);
    }

    /// <summary>Revoca en el gestor de secretos una credencial dinamica por su lease. Idempotente.</summary>
    public interface IRevocadorCredencial
    {
        void Revocar(string leaseId);
    }

    /// <summary>
    /// Corta en el motor de BD las sesiones de un usuario: revocar o borrar un usuario no siempre
    /// cierra sus sesiones abiertas.
    /// </summary>
    public interface ITerminadorSesiones
    {
        /// <summary>Impide nuevos accesos y termina sus sesiones. Devuelve cuantas quedan vivas.</summary>
        int Terminar(Descriptor descriptor, string usuario);

        int Contar(Descriptor descriptor, string usuario);

        /// <summary>
        /// Como <see cref="Contar"/>, pero nunca de menos: suma las sesiones que ya no se pueden atribuir a nadie y
        /// podrian ser suyas (en PostgreSQL, las de un usuario borrado).
        /// </summary>
        int ContarPosibles(Descriptor descriptor, string usuario) => Contar(descriptor, usuario);

        /// <summary>
        /// Termina las sesiones <b>de este pool</b> cuyo usuario ya no existe. Devuelve cuantas encontro. Reconoce las
        /// suyas por su <see cref="Fuentes.MarcaSesion"/>: las ajenas a GO, o sin marca, no se tocan.
        /// </summary>
        int TerminarHuerfanas(Descriptor descriptor);
    }
}
