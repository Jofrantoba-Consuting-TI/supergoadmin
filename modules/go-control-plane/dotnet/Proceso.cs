using System;
using System.Collections.Generic;
using System.Security.Cryptography;
using System.Text;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.Crypto;

namespace Jofrantoba.Go.ControlPlane.Proceso
{
    /// <summary>Resultado de EmitirConcesion: el token opaco (para la app) y la concesion emitida.</summary>
    public sealed record ResultadoEmision(string TokenOpaco, Concesion Concesion);

    /// <summary>No existe descriptor de conexion para la (empresa, rol) dada.</summary>
    public class DescriptorNoEncontradoException : Exception
    {
        public DescriptorNoEncontradoException(string empresa, string rol)
            : base($"sin descriptor para (empresa={empresa}, rol={rol})") { }
    }

    /// <summary>La politica del rol no permite la operacion solicitada (fail-closed).</summary>
    public class AccesoDenegadoException : Exception
    {
        public AccesoDenegadoException(string rol, string operacion)
            : base($"el rol '{rol}' no permite la operacion '{operacion}'") { }

        public AccesoDenegadoException(string motivo) : base(motivo) { }
    }

    /// <summary>
    /// Plan de conexion resuelto por GO: el <see cref="Descriptor"/> (a donde) y la
    /// <see cref="CredencialEfimera"/> (con que credencial dinamica). El secreto vive aqui solo
    /// el instante de abrir el pool; no cruza la frontera. Paridad con PlanConexion de Java.
    /// </summary>
    public sealed record PlanConexion(Descriptor Descriptor, CredencialEfimera Credencial)
    {
        /// <summary>URL JDBC base derivada del descriptor, por motor (paridad con la forma de Java).</summary>
        public string JdbcUrl()
        {
            string host = Descriptor.Host;
            int puerto = Descriptor.Puerto;
            string bd = Descriptor.BaseDatos;
            return Descriptor.Motor switch
            {
                "POSTGRESQL" => $"jdbc:postgresql://{host}:{puerto}/{bd}",
                "MYSQL" => $"jdbc:mysql://{host}:{puerto}/{bd}",
                "SQLSERVER" => $"jdbc:sqlserver://{host}:{puerto};databaseName={bd}",
                "ORACLE" => $"jdbc:oracle:thin:@//{host}:{puerto}/{bd}",
                _ => throw new ArgumentException("motor no soportado: " + Descriptor.Motor)
            };
        }

        /// <summary>Clave de pool (empresa, rol de su fuente, version): el pool se reusa; la version sube al rotar.</summary>
        public ClavePool ClavePool() => new(Descriptor.Empresa,
            Fuentes.RolCalificado(Descriptor.Fuente, Descriptor.Rol), "1");
    }

    /// <summary>Clave de reuso de pool.</summary>
    public sealed record ClavePool(string Empresa, string Rol, string Version);

    /// <summary>
    /// Caso de uso <b>EmitirConcesion</b> (y resolver / revocar). Pertenece a <b>Process</b>
    /// (ADR-001 MPC-Limpio): depende solo del puerto <see cref="IRegistroConcesion"/>; no conoce
    /// Valkey, OpenBao ni criptografia. El token es opaco (>= 256 bits aleatorios) y
    /// <see cref="Resolver"/> es fail-closed. Paridad con ProcesoConcesion de Java.
    /// </summary>
    public sealed class ProcesoConcesion
    {
        /// <summary>Lista de revocacion neutra: nada revocado (para usos sin kill switch).</summary>
        private sealed class SinRevocacion : IListaRevocacion
        {
            public void RevocarEmpresa(string empresa, DateTimeOffset cuando) { }
            public void RevocarUsuario(string empresa, string usuarioFinal, DateTimeOffset cuando) { }
            public DateTimeOffset? RevocadoEmpresa(string empresa) => null;
            public DateTimeOffset? RevocadoUsuario(string empresa, string usuarioFinal) => null;
        }

        private static readonly IListaRevocacion NeutraRevocacion = new SinRevocacion();

        private readonly IRegistroConcesion _registro;
        private readonly IListaRevocacion _revocaciones;
        private readonly Func<DateTimeOffset> _reloj;

        public ProcesoConcesion(IRegistroConcesion registro)
            : this(registro, NeutraRevocacion, () => DateTimeOffset.UtcNow) { }

        public ProcesoConcesion(IRegistroConcesion registro, Func<DateTimeOffset> reloj)
            : this(registro, NeutraRevocacion, reloj) { }

        public ProcesoConcesion(IRegistroConcesion registro, IListaRevocacion revocaciones)
            : this(registro, revocaciones, () => DateTimeOffset.UtcNow) { }

        public ProcesoConcesion(IRegistroConcesion registro, IListaRevocacion revocaciones, Func<DateTimeOffset> reloj)
        {
            _registro = registro;
            _revocaciones = revocaciones;
            _reloj = reloj;
        }

        /// <summary>Emite una concesion para (empresa, rol, usuarioFinal) con vigencia <paramref name="ttl"/>.</summary>
        public ResultadoEmision Emitir(string empresa, string rol, string usuarioFinal, TimeSpan ttl) =>
            Emitir(empresa, Fuentes.Principal, rol, usuarioFinal, ttl);

        /// <summary>Como la anterior, para una fuente de la empresa.</summary>
        public ResultadoEmision Emitir(string empresa, string fuente, string rol, string usuarioFinal, TimeSpan ttl)
        {
            DateTimeOffset ahora = _reloj();
            var c = new Concesion(Guid.NewGuid().ToString(), empresa, rol, usuarioFinal, ahora, ahora + ttl, fuente);
            string token = NuevoTokenOpaco();
            _registro.Guardar(c, token, ttl);
            return new ResultadoEmision(token, c);
        }

        /// <summary>Resuelve una concesion vigente; null si no existe, ya expiro o fue revocada (fail-closed).</summary>
        public Concesion? Resolver(string tokenOpaco)
        {
            Concesion? c = _registro.Resolver(tokenOpaco);
            if (c is null) return null;
            if (!(c.ExpiraEn > _reloj())) return null;
            if (EstaRevocada(c)) return null;
            return c;
        }

        public void Revocar(string tokenOpaco) => _registro.Revocar(tokenOpaco);

        private bool EstaRevocada(Concesion c) => Revocado(c.Empresa, c.UsuarioFinal, c.EmitidaEn);

        /// <summary>Kill switch (GO-18): lo emitido en o antes del corte de su empresa o usuario ya no vale.</summary>
        public bool Revocado(string empresa, string usuarioFinal, DateTimeOffset emitidoEn) =>
            RevocadaRespecto(emitidoEn, _revocaciones.RevocadoEmpresa(empresa))
                || RevocadaRespecto(emitidoEn, _revocaciones.RevocadoUsuario(empresa, usuarioFinal));

        /// <summary>Lo que falta para usarlo en produccion; vacio = nada.</summary>
        public System.Collections.Generic.IReadOnlyList<string> ProblemasProduccion()
        {
            var faltan = new System.Collections.Generic.List<string>();
            if (_registro is ISoloPruebas)
            {
                faltan.Add("las concesiones se guardan en la memoria de una replica");
            }
            if (_revocaciones is SinRevocacion)
            {
                faltan.Add("las concesiones no consultan ninguna lista de revocacion");
            }
            else if (_revocaciones is ISoloPruebas)
            {
                faltan.Add("las revocaciones solo las ve la replica que las recibe");
            }
            return faltan;
        }

        private static bool RevocadaRespecto(DateTimeOffset emitida, DateTimeOffset? corte)
            => corte.HasValue && emitida <= corte.Value;

        private static string NuevoTokenOpaco()
        {
            byte[] b = RandomNumberGenerator.GetBytes(32); // 256 bits
            return Convert.ToBase64String(b).TrimEnd('=').Replace('+', '-').Replace('/', '_');
        }
    }

    /// <summary>
    /// Caso de uso <b>ResolverDatasource</b> (Process, ADR-001). Dada una (empresa, fuente, rol): busca el
    /// descriptor, obtiene una credencial efimera y devuelve el <see cref="PlanConexion"/>. Habla por
    /// puertos; no conoce el motor ni OpenBao. Paridad con ProcesoDatasource de Java.
    /// </summary>
    public sealed class ProcesoDatasource
    {
        private readonly IRepositorioDescriptor _repositorio;
        private readonly IProveedorCredencial _proveedor;

        public ProcesoDatasource(IRepositorioDescriptor repositorio, IProveedorCredencial proveedor)
        {
            _repositorio = repositorio;
            _proveedor = proveedor;
        }

        public PlanConexion Resolver(string empresa, string rol) => Resolver(empresa, Fuentes.Principal, rol);

        public PlanConexion Resolver(string empresa, string fuente, string rol)
        {
            Descriptor descriptor = _repositorio.Buscar(empresa, fuente, rol)
                ?? throw new DescriptorNoEncontradoException(empresa, Fuentes.RolCalificado(fuente, rol));
            CredencialEfimera credencial = _proveedor.Obtener(descriptor);
            return new PlanConexion(descriptor, credencial);
        }
    }

    /// <summary>
    /// Caso de uso <b>PublicarAuditoria</b> (Process, ADR-001). Encadena cada evento con el anterior
    /// mediante HMAC-SHA-256 (go-crypto): el hash depende de los campos y del hash previo, de modo que
    /// alterar u ordenar mal un evento rompe la cadena (tamper-evident). Paridad con ProcesoAuditoria.
    /// </summary>
    public sealed class ProcesoAuditoria
    {
        /// <summary>Hash raiz de la cadena (antes del primer evento).</summary>
        public static readonly string Genesis = new string('0', 64);

        private const string Sep = "\u001f";

        private readonly IPublicadorAuditoria _publicador;

        /// <summary>Lo que falta para usarlo en produccion; vacio = nada.</summary>
        public System.Collections.Generic.IReadOnlyList<string> ProblemasProduccion() => _publicador is ISoloPruebas
            ? new[] { "la auditoria se guarda en memoria y se pierde al reiniciar" } : Array.Empty<string>();

        private readonly byte[] _claveCadena;
        private string _ultimoHash = Genesis;

        public ProcesoAuditoria(IPublicadorAuditoria publicador, byte[] claveCadena)
        {
            _publicador = publicador;
            _claveCadena = (byte[])claveCadena.Clone();
        }

        /// <summary>Registra y publica un evento atribuido al usuario final, encadenado al previo.</summary>
        public EventoAuditoria Registrar(string empresa, string usuarioFinal, string accion, string recurso)
        {
            string id = Guid.NewGuid().ToString();
            DateTimeOffset en = DateTimeOffset.FromUnixTimeMilliseconds(DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
            string hashPrevio = _ultimoHash;
            string hash = Hash(_claveCadena, id, empresa, usuarioFinal, accion, recurso, en, hashPrevio);

            var evento = new EventoAuditoria(id, empresa, usuarioFinal, accion, recurso, en, hashPrevio, hash);
            _publicador.Publicar(evento);
            _ultimoHash = hash;
            return evento;
        }

        /// <summary>Verifica enlaces y hashes de la cadena completa desde <see cref="Genesis"/>.</summary>
        public static bool VerificarCadena(byte[] claveCadena, IReadOnlyList<EventoAuditoria> eventos)
        {
            string previo = Genesis;
            foreach (EventoAuditoria e in eventos)
            {
                if (previo != e.HashPrevio) return false; // enlace roto (faltante o reordenado)
                string recomputado = Hash(claveCadena,
                    e.IdEvento, e.Empresa, e.UsuarioFinal, e.Accion, e.Recurso, e.En, e.HashPrevio);
                if (recomputado != e.Hash) return false;   // evento manipulado
                previo = e.Hash;
            }
            return true;
        }

        private static string Hash(byte[] clave, string id, string empresa, string usuarioFinal,
            string accion, string recurso, DateTimeOffset en, string hashPrevio)
        {
            string canonico = string.Join(Sep,
                id, empresa, usuarioFinal, accion, recurso,
                en.ToUnixTimeMilliseconds().ToString(), hashPrevio);
            return GoSym1.ToHex(GoSym1.BlindIndex(clave, Encoding.UTF8.GetBytes(canonico)));
        }
    }

    /// <summary>
    /// Caso de uso <b>AutorizarOperacion</b> (T3). Decisor de acceso (ADR-001 ley #5): consulta la
    /// politica del rol y decide aqui. Default-deny; la negacion se audita. Paridad con Java.
    /// </summary>
    public sealed class AutorizarOperacion
    {
        private readonly IRepositorioPolitica _politicas;
        private readonly ProcesoAuditoria? _auditoria;

        public AutorizarOperacion(IRepositorioPolitica politicas) : this(politicas, null) { }

        public AutorizarOperacion(IRepositorioPolitica politicas, ProcesoAuditoria? auditoria)
        {
            _politicas = politicas;
            _auditoria = auditoria;
        }

        /// <summary>Permite la operacion? Audita la negacion.</summary>
        public bool Permite(Concesion concesion, string operacion)
        {
            bool ok = _politicas.OperacionesPermitidas(concesion.Empresa, concesion.RolCalificado).Contains(operacion);
            if (!ok && _auditoria is not null)
            {
                _auditoria.Registrar(concesion.Empresa, concesion.UsuarioFinal,
                    "ACCESO_DENEGADO:" + operacion, concesion.RolCalificado);
            }
            return ok;
        }

        /// <summary>Exige la autorizacion; lanza <see cref="AccesoDenegadoException"/> si esta denegada.</summary>
        public void Exigir(Concesion concesion, string operacion)
        {
            if (!Permite(concesion, operacion))
                throw new AccesoDenegadoException(concesion.RolCalificado, operacion);
        }
    }

    /// <summary>
    /// Caso de uso <b>RevocarAcceso</b> (kill switch, T1). Registra el corte de revocacion por usuario
    /// o por empresa y lo deja auditado. Revocar es O(1) e inmediato (epoca). Paridad con Java.
    /// </summary>
    public sealed class RevocarAcceso
    {
        private readonly IListaRevocacion _revocaciones;
        private readonly ProcesoAuditoria? _auditoria;
        private readonly Func<DateTimeOffset> _reloj;

        public RevocarAcceso(IListaRevocacion revocaciones)
            : this(revocaciones, null, () => DateTimeOffset.UtcNow) { }

        public RevocarAcceso(IListaRevocacion revocaciones, ProcesoAuditoria? auditoria)
            : this(revocaciones, auditoria, () => DateTimeOffset.UtcNow) { }

        public RevocarAcceso(IListaRevocacion revocaciones, ProcesoAuditoria? auditoria, Func<DateTimeOffset> reloj)
        {
            _revocaciones = revocaciones;
            _auditoria = auditoria;
            _reloj = reloj;
        }

        /// <summary>Revoca todas las concesiones vigentes de un usuario (emitidas hasta ahora).</summary>
        public void RevocarUsuario(string empresa, string usuarioFinal)
        {
            _revocaciones.RevocarUsuario(empresa, usuarioFinal, _reloj());
            _auditoria?.Registrar(empresa, usuarioFinal, "REVOCAR_USUARIO", "concesiones");
        }

        /// <summary>Revoca todas las concesiones vigentes de una empresa (kill switch).</summary>
        public void RevocarEmpresa(string empresa)
        {
            _revocaciones.RevocarEmpresa(empresa, _reloj());
            _auditoria?.Registrar(empresa, "*", "REVOCAR_EMPRESA", "concesiones");
        }
    }
}
