using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Data.Common;
using System.Linq;
using System.Security.Cryptography;
using System.Text;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.ControlPlane.Proceso;
using Jofrantoba.Go.Crypto;

namespace Jofrantoba.Go.ControlPlane.Adaptador
{
    /// <summary>Serializacion minimal de Concesion (sin dependencias). Campos separados por US (0x1F).</summary>
    internal static class SerializadorConcesion
    {
        private const string Sep = "\u001f";

        public static byte[] ABytes(Concesion c)
        {
            string s = string.Join(Sep,
                c.IdConcesion, c.Empresa, c.Rol, c.UsuarioFinal,
                c.EmitidaEn.ToUnixTimeMilliseconds().ToString(),
                c.ExpiraEn.ToUnixTimeMilliseconds().ToString(), c.Fuente);
            return Encoding.UTF8.GetBytes(s);
        }

        public static Concesion DeBytes(byte[] b)
        {
            string[] p = Encoding.UTF8.GetString(b).Split(Sep, StringSplitOptions.None);
            return new Concesion(p[0], p[1], p[2], p[3],
                DateTimeOffset.FromUnixTimeMilliseconds(long.Parse(p[4])),
                DateTimeOffset.FromUnixTimeMilliseconds(long.Parse(p[5])), p[6]);
        }
    }

    /// <summary>
    /// Adaptador Control-Out de <see cref="IRegistroConcesion"/> para dev/test, fiel al contrato del
    /// adaptador Valkey: la concesion se guarda <b>cifrada</b> (AES-256-GCM + AAD), la llave es
    /// HMAC(kIndex, token) (el token nunca es la llave, GO-01) y la entrada expira por TTL. Paridad Java.
    /// </summary>
    public sealed class RegistroConcesionCifradoEnMemoria : IRegistroConcesion, ISoloPruebas
    {
        private sealed record Entrada(byte[] Nonce, byte[] Aad, byte[] Sellado, DateTimeOffset Expira);

        private readonly ConcurrentDictionary<string, Entrada> _almacen = new();
        private readonly byte[] _kIndex;
        private readonly byte[] _kSeal;

        /// <param name="kIndex">llave HMAC del indice ciego</param>
        /// <param name="kSeal">llave AES-256 (32 bytes)</param>
        public RegistroConcesionCifradoEnMemoria(byte[] kIndex, byte[] kSeal)
        {
            _kIndex = (byte[])kIndex.Clone();
            _kSeal = (byte[])kSeal.Clone();
        }

        public void Guardar(Concesion c, string tokenOpaco, TimeSpan ttl)
        {
            byte[] nonce = RandomNumberGenerator.GetBytes(12);
            byte[] aad = Encoding.UTF8.GetBytes(c.Empresa + "|concesion");
            byte[] sellado = GoSym1.Seal(_kSeal, nonce, aad, SerializadorConcesion.ABytes(c));
            _almacen[Indice(tokenOpaco)] = new Entrada(nonce, aad, sellado, c.ExpiraEn);
        }

        public Concesion? Resolver(string tokenOpaco)
        {
            string idx = Indice(tokenOpaco);
            if (!_almacen.TryGetValue(idx, out Entrada? e)) return null;
            if (e.Expira < DateTimeOffset.UtcNow)
            {
                _almacen.TryRemove(idx, out _); // TTL: limpia la entrada expirada
                return null;
            }
            byte[] plano = GoSym1.Open(_kSeal, e.Nonce, e.Aad, e.Sellado);
            return SerializadorConcesion.DeBytes(plano);
        }

        public void Revocar(string tokenOpaco) => _almacen.TryRemove(Indice(tokenOpaco), out _);

        private string Indice(string token)
            => GoSym1.ToHex(GoSym1.BlindIndex(_kIndex, Encoding.UTF8.GetBytes(token)));

        // --- solo para pruebas: confirma que NADA se guarda en claro ---
        public bool AlgunBlobContieneTexto(string needle)
        {
            byte[] n = Encoding.UTF8.GetBytes(needle);
            return _almacen.Values.Any(e => Contiene(e.Sellado, n));
        }

        private static bool Contiene(byte[] hay, byte[] needle)
        {
            if (needle.Length == 0 || hay.Length < needle.Length) return false;
            for (int i = 0; i + needle.Length <= hay.Length; i++)
            {
                bool match = true;
                for (int j = 0; j < needle.Length; j++)
                {
                    if (hay[i + j] != needle[j]) { match = false; break; }
                }
                if (match) return true;
            }
            return false;
        }
    }

    /// <summary>
    /// Adaptador Control-Out de <see cref="IListaRevocacion"/> para dev/test: instante de corte por
    /// empresa y por (empresa, usuario), quedandose con el mas reciente (monotono). Paridad Java.
    /// </summary>
    public sealed class ListaRevocacionEnMemoria : IListaRevocacion, ISoloPruebas
    {
        private const string Sep = "\u001f";

        private readonly ConcurrentDictionary<string, DateTimeOffset> _empresas = new();
        private readonly ConcurrentDictionary<string, DateTimeOffset> _usuarios = new();

        public void RevocarEmpresa(string empresa, DateTimeOffset cuando)
            => _empresas.AddOrUpdate(empresa, cuando, (_, actual) => MasReciente(actual, cuando));

        public void RevocarUsuario(string empresa, string usuarioFinal, DateTimeOffset cuando)
            => _usuarios.AddOrUpdate(empresa + Sep + usuarioFinal, cuando, (_, actual) => MasReciente(actual, cuando));

        public DateTimeOffset? RevocadoEmpresa(string empresa)
            => _empresas.TryGetValue(empresa, out var v) ? v : null;

        public DateTimeOffset? RevocadoUsuario(string empresa, string usuarioFinal)
            => _usuarios.TryGetValue(empresa + Sep + usuarioFinal, out var v) ? v : null;

        private static DateTimeOffset MasReciente(DateTimeOffset a, DateTimeOffset b) => b > a ? b : a;
    }

    /// <summary>
    /// Adaptador Control-Out de <see cref="IPublicadorAuditoria"/> para dev/test: acumula los eventos
    /// en orden de publicacion (append-only). En produccion lo reemplaza un adaptador WORM. Paridad Java.
    /// </summary>
    public sealed class PublicadorAuditoriaEnMemoria : IPublicadorAuditoria, ISoloPruebas
    {
        private readonly List<EventoAuditoria> _eventos = new();
        private readonly object _candado = new();

        public void Publicar(EventoAuditoria evento)
        {
            lock (_candado) { _eventos.Add(evento); }
        }

        /// <summary>Vista inmutable de la cadena publicada, en orden.</summary>
        public IReadOnlyList<EventoAuditoria> Eventos()
        {
            lock (_candado) { return _eventos.ToArray(); }
        }
    }

    /// <summary>
    /// Adaptador Control-Out de <see cref="IRepositorioPolitica"/> para dev/test: politica por
    /// (empresa, rol) en memoria. Default-deny (rol sin politica -> conjunto vacio). Paridad Java.
    /// </summary>
    public sealed class RepositorioPoliticaEnMemoria : IRepositorioPolitica
    {
        private const string Sep = "\u001f";

        private readonly ConcurrentDictionary<string, ISet<string>> _porRol = new();

        /// <summary>Define las operaciones permitidas de un rol (encadenable).</summary>
        public RepositorioPoliticaEnMemoria Define(string empresa, string rol, params string[] operaciones)
        {
            _porRol[empresa + Sep + rol] = new HashSet<string>(operaciones);
            return this;
        }

        public ISet<string> OperacionesPermitidas(string empresa, string rol)
            => _porRol.TryGetValue(empresa + Sep + rol, out var v) ? v : new HashSet<string>();
    }

    /// <summary>
    /// Abre una conexion con las credenciales dadas (en produccion, respaldada por un pool por
    /// (empresa, rol, version); en pruebas, un doble). Aislar esto permite probar Control-Out sin BD.
    /// </summary>
    public delegate DbConnection AbridorConexion(string jdbcUrl, string usuario, char[] secreto);

    /// <summary>Falla al resolver o abrir la conexion.</summary>
    public sealed class ResolucionDatasourceException : Exception
    {
        public ResolucionDatasourceException(string msg, Exception causa) : base(msg, causa) { }
    }

    /// <summary>
    /// Adaptador Control-Out de <see cref="IFuenteDatosMultiTenant"/>: obtiene una conexion ya resuelta
    /// por GO (descriptor + credencial dinamica), con la credencial efimera del proveedor, nunca del
    /// llamador (GO-08). El secreto se borra al abrir. La identidad se propaga en S3. Paridad Java.
    /// </summary>
    public sealed class FuenteDatosMultiTenantJdbc : IFuenteDatosMultiTenant
    {
        /// <summary>Propagador neutro: no toca la conexion (para usos sin identidad de usuario final).</summary>
        private sealed class SinPropagacion : IPropagadorIdentidad
        {
            public DbConnection Aplicar(DbConnection c, Concesion concesion) => c;
            public void Revertir(DbConnection c) { }
        }

        private static readonly IPropagadorIdentidad Neutra = new SinPropagacion();

        private readonly ProcesoDatasource _servicio;
        private readonly AbridorConexion _abridor;
        private readonly IPropagadorIdentidad _propagador;

        public FuenteDatosMultiTenantJdbc(ProcesoDatasource servicio, AbridorConexion abridor)
            : this(servicio, abridor, Neutra) { }

        public FuenteDatosMultiTenantJdbc(ProcesoDatasource servicio, AbridorConexion abridor,
            IPropagadorIdentidad propagador)
        {
            _servicio = servicio;
            _abridor = abridor;
            _propagador = propagador;
        }

        public DbConnection GetConnection(Concesion concesion)
        {
            PlanConexion plan = _servicio.Resolver(concesion.Empresa, concesion.Fuente, concesion.Rol);
            CredencialEfimera cred = plan.Credencial;
            DbConnection c;
            try
            {
                // Se abre con la credencial DINAMICA (del proveedor), no con una del llamador.
                c = _abridor(plan.JdbcUrl(), cred.Usuario, cred.Secreto);
            }
            catch (DbException e)
            {
                throw new ResolucionDatasourceException("no se pudo abrir la conexion", e);
            }
            finally
            {
                cred.Limpiar(); // el secreto efimero no permanece en memoria
            }
            try
            {
                // S3: propaga la identidad del usuario final (de la concesion) para RLS (fail-closed).
                return _propagador.ParaMotor(plan.Descriptor.Motor).Aplicar(c, concesion);
            }
            catch (Exception)
            {
                CerrarSilencioso(c);
                throw;
            }
        }

        private static void CerrarSilencioso(DbConnection c)
        {
            try { c.Close(); } catch (DbException) { /* se descarta: ya propagamos el fallo original */ }
        }

        /// <summary>GO-08: GO no acepta usuario/clave del llamador. Esta sobrecarga intercepta el mal uso.</summary>
        public DbConnection GetConnection(string usuario, string clave)
            => throw new NotSupportedException(
                "GO-08: GO no acepta usuario/clave; usa GetConnection(concesion)");
    }
}
