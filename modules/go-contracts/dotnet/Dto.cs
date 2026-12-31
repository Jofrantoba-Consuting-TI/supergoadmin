using System;
using System.Collections.Generic;
using System.Text.RegularExpressions;

namespace Jofrantoba.Go.Contracts.Dto
{
    /// <summary>Concesion de acceso. NO contiene secretos. Paridad con la Concesion de Java.</summary>
    public sealed record Concesion(
        string IdConcesion,
        string Empresa,
        string Rol,
        string UsuarioFinal,
        DateTimeOffset EmitidaEn,
        DateTimeOffset ExpiraEn,
        string Fuente = Fuentes.Principal)
    {
        public string Fuente { get; init; } = Fuentes.Validar(Fuente);

        /// <summary>Ver <see cref="Fuentes.RolCalificado"/>.</summary>
        public string RolCalificado => Fuentes.RolCalificado(Fuente, Rol);
    }

    /// <summary>Descriptor de conexion. <c>SecretoRef</c> es una REFERENCIA, nunca el secreto.</summary>
    public sealed record Descriptor(
        string IdDescriptor,
        string Empresa,
        string Rol,
        string Motor,          // POSTGRESQL | MYSQL | SQLSERVER | ORACLE
        string Host,
        int Puerto,
        string BaseDatos,
        string ModoIdentidad,  // SET_ROLE | PROXY | SET_SESSION_AUTHORIZATION
        string SecretoRef,
        string Fuente = Fuentes.Principal)
    {
        public string Fuente { get; init; } = Fuentes.Validar(Fuente);

        /// <summary>La base a la que apunta: <c>POSTGRESQL://host:5432/ventas</c>. Igual en Java.</summary>
        public string Destino => FormattableString.Invariant($"{Motor}://{Host.ToLowerInvariant()}:{Puerto}/{BaseDatos}");
    }

    /// <summary>
    /// Una <b>fuente</b> es el nombre logico de una base de datos de la empresa ("ventas", "rrhh"). Cada pool
    /// se identifica por (empresa, fuente, rol); quien no indica fuente usa <see cref="Principal"/>.
    /// </summary>
    public static class Fuentes
    {
        public const string Principal = "principal";

        private const char SEP = '\u001f';
        private static readonly Regex Valida = new(@"\A[a-z0-9][a-z0-9_-]{0,62}\z", RegexOptions.CultureInvariant);

        /// <summary>Devuelve la fuente (null es la principal), o falla si el nombre no es valido.</summary>
        public static string Validar(string? fuente) =>
            fuente == null ? Principal
            : Valida.IsMatch(fuente) ? fuente
            : throw new ArgumentException("fuente no valida: use minusculas, numeros, '-' o '_', hasta 63 caracteres", nameof(fuente));

        /// <summary>
        /// El rol dentro de su fuente: <c>rrhh:lectura</c>; en la principal, solo <c>lectura</c>. Es el rol que
        /// debe traer el token, el de la politica de operaciones y el de la rotacion: tener <c>lectura</c> en
        /// una base no da acceso a otra.
        /// </summary>
        public static string RolCalificado(string? fuente, string rol) =>
            Validar(fuente) == Principal ? rol : fuente + ":" + rol;

        /// <summary>
        /// Nombre de aplicacion con el que las conexiones de este pool se presentan a la BD. Permite reconocerlas aunque
        /// su usuario ya no exista. Igual en Java.
        /// </summary>
        public static string MarcaSesion(string empresa, string? fuente, string rol) =>
            "go-" + Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(
                System.Text.Encoding.UTF8.GetBytes(empresa + SEP + RolCalificado(fuente, rol))), 0, 8).ToLowerInvariant();

        /// <summary>Ambito del cupo: cada fuente tiene su propio limite. En la principal es la empresa.</summary>
        public static string AmbitoCupo(string empresa, string? fuente) =>
            empresa.Length == 0 || empresa.Contains(SEP) ? throw new ArgumentException("nombre de empresa no valido", nameof(empresa))
            : Validar(fuente) == Principal ? empresa : empresa + SEP + fuente;

        /// <summary>
        /// Ambito del cupo de un servidor de BD, que comparten todas las empresas con bases en el. Es el servidor tal
        /// como esta escrito en el descriptor: un alias o la IP del mismo equipo cuentan aparte.
        /// </summary>
        public static string AmbitoServidor(string motor, string host, int puerto) =>
            string.Join(SEP, "", motor, host.ToLowerInvariant(), puerto.ToString(System.Globalization.CultureInfo.InvariantCulture));

        /// <summary>El servidor de un <see cref="AmbitoServidor"/>; null si es el ambito de una base.</summary>
        public static (string Motor, string Host, int Puerto)? DeAmbitoServidor(string ambito)
        {
            string[] p = ambito.Split(SEP);
            return p[0].Length > 0 ? null : (p[1], p[2], int.Parse(p[3], System.Globalization.CultureInfo.InvariantCulture));
        }

        /// <summary>(empresa, fuente) de un <see cref="AmbitoCupo"/>.</summary>
        public static (string Empresa, string Fuente) DeAmbitoCupo(string ambito)
        {
            int i = ambito.IndexOf(SEP);
            return i < 0 ? (ambito, Principal) : (ambito[..i], ambito[(i + 1)..]);
        }
    }

    /// <summary>
    /// Credencial dinamica efimera (Vault/OpenBao). Vive SOLO en Process; no cruza la frontera.
    /// </summary>
    public sealed record CredencialEfimera(
        string Usuario,
        char[] Secreto,
        string LeaseId,
        DateTimeOffset ExpiraEn)
    {
        /// <summary>Borra el secreto de memoria cuando ya no se necesita.</summary>
        public void Limpiar()
        {
            if (Secreto != null) Array.Clear(Secreto, 0, Secreto.Length);
        }
    }

    /// <summary>Evento de auditoria encadenado (hash-chain).</summary>
    public sealed record EventoAuditoria(
        string IdEvento,
        string Empresa,
        string UsuarioFinal,
        string Accion,
        string Recurso,
        DateTimeOffset En,
        string HashPrevio,
        string Hash);

    /// <summary>
    /// Pool de (empresa, fuente, rol) definido por un administrador en el plano de control. <c>Tamano</c>: conexiones
    /// que puede abrir cada replica; el total del cluster lo limita el cupo.
    /// </summary>
    public sealed record DefinicionPool
    {
        public DefinicionPool(Descriptor descriptor, int tamano)
        {
            Descriptor = descriptor;
            Tamano = tamano >= 1
                ? tamano
                : throw new ArgumentException($"el tamaño del pool debe ser >= 1 (fue {tamano})", nameof(tamano));
        }

        public Descriptor Descriptor { get; }
        public int Tamano { get; }
    }

    /// <summary>Lo que afirma del usuario un token del IdP <b>ya verificado</b>.</summary>
    public sealed record IdentidadVerificada(string Usuario, string Empresa, IReadOnlySet<string> Roles,
        DateTimeOffset EmitidaEn, DateTimeOffset ExpiraEn);

    /// <summary>
    /// Lo que una aplicacion quiere usar. No incluye que aplicacion es: eso lo comprueba el plano de control en el canal.
    /// </summary>
    /// <param name="Servicio">nombre logico de la base; el plano de control dice que fuente la atiende en este entorno</param>
    /// <param name="Perfil">el rol</param>
    /// <param name="Maquina">sin usuario final (procesos por lotes); requiere una concesion propia de ese tipo</param>
    public sealed record AmbitoAcceso(string Empresa, string Servicio, string Perfil, bool Maquina = false);

    /// <summary>Respuesta del plano de control para un <see cref="AmbitoAcceso"/>. No contiene secretos.</summary>
    /// <param name="Concesion">nombre de la concesion aprobada que la respalda</param>
    /// <param name="Workload">quien comprobo el plano de control que es la aplicacion: <c>tiendapay/pagos-api</c></param>
    /// <param name="Fuente">base de la empresa que atiende el servicio en este entorno</param>
    /// <param name="Operaciones">lo que permite la politica</param>
    /// <param name="ConcesionExpira">ninguna sesion dura mas</param>
    /// <param name="Vigencia">cuanto sirve sin volver a preguntar; no se extiende si el plano de control no responde</param>
    public sealed record Autorizacion(string Concesion, string Workload, string Entorno, string Fuente,
        IReadOnlySet<string> Operaciones, int VersionPolitica, DateTimeOffset ConcesionExpira, TimeSpan Vigencia);
}
