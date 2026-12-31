using System;
using System.Buffers.Binary;
using System.Security.Cryptography;
using System.Text;
using Jofrantoba.Go.Contracts.Dto;
using Jofrantoba.Go.Contracts.Puerto;
using Jofrantoba.Go.Crypto;
using StackExchange.Redis;

namespace Jofrantoba.Go.Adapters.Valkey
{
    /// <summary>
    /// Adaptador Control-Out de <see cref="IRegistroConcesion"/> sobre <b>Valkey</b> (ADR-013):
    /// reemplazo directo del adaptador en memoria, sin tocar Process. Paridad con el Java.
    /// <list type="bullet">
    ///   <item>la concesion se guarda <b>cifrada</b> (AES-256-GCM + AAD, go-crypto);</item>
    ///   <item>la clave es <b>HMAC(kIndex, token)</b> con prefijo de namespace — el token nunca es la clave (GO-01);</item>
    ///   <item>el TTL lo impone Valkey (SETEX); al leer se valida expiracion (fail-closed).</item>
    /// </list>
    /// </summary>
    public sealed class RegistroConcesionValkey : IRegistroConcesion
    {
        private readonly IDatabase _db;
        private readonly byte[] _kIndex;
        private readonly byte[] _kSeal;
        private readonly string _prefijo;

        public RegistroConcesionValkey(IDatabase db, byte[] kIndex, byte[] kSeal, string prefijo)
        {
            _db = db;
            _kIndex = (byte[])kIndex.Clone();
            _kSeal = (byte[])kSeal.Clone();
            _prefijo = prefijo;
        }

        public void Guardar(Concesion c, string tokenOpaco, TimeSpan ttl)
        {
            byte[] nonce = RandomNumberGenerator.GetBytes(12);
            byte[] aad = Encoding.UTF8.GetBytes(c.Empresa + "|concesion");
            byte[] ct = GoSym1.Seal(_kSeal, nonce, aad, MarcoConcesion.Serializar(c));
            long segundos = Math.Max(1, (long)Math.Ceiling(ttl.TotalMilliseconds / 1000.0));
            _db.StringSet(Clave(tokenOpaco), MarcoConcesion.Empaquetar(nonce, aad, ct), TimeSpan.FromSeconds(segundos));
        }

        public Concesion? Resolver(string tokenOpaco)
        {
            RedisValue raw = _db.StringGet(Clave(tokenOpaco));
            if (raw.IsNull)
            {
                return null; // expiro (TTL de Valkey) o no existe
            }
            MarcoConcesion.Desempaquetado d = MarcoConcesion.Desempaquetar((byte[])raw!);
            Concesion c = MarcoConcesion.Deserializar(GoSym1.Open(_kSeal, d.Nonce, d.Aad, d.Ciphertext));
            if (c.ExpiraEn < DateTimeOffset.UtcNow)
            {
                return null; // defensa: fail-closed aunque Valkey no haya purgado aun
            }
            return c;
        }

        public void Revocar(string tokenOpaco) => _db.KeyDelete(Clave(tokenOpaco));

        /// <summary>Clave binaria: prefijo namespace + HMAC(kIndex, token) en hex.</summary>
        private byte[] Clave(string token)
        {
            string idx = _prefijo + GoSym1.ToHex(GoSym1.BlindIndex(_kIndex, Encoding.UTF8.GetBytes(token)));
            return Encoding.UTF8.GetBytes(idx);
        }
    }

    /// <summary>
    /// Empaqueta/serializa una concesion cifrada para Valkey. El valor almacenado es
    /// [nonce(12)][aadLen(2 big-endian)][aad][ciphertext]; el texto plano serializa los campos
    /// de <see cref="Concesion"/> con separador US (0x1F). Paridad binaria con MarcoConcesion de Java.
    /// </summary>
    internal static class MarcoConcesion
    {
        private const char SEP = '\u001f';

        public static byte[] Serializar(Concesion c)
        {
            string s = string.Join(SEP,
                c.IdConcesion, c.Empresa, c.Rol, c.UsuarioFinal,
                c.EmitidaEn.ToUnixTimeMilliseconds().ToString(),
                c.ExpiraEn.ToUnixTimeMilliseconds().ToString());
            if (c.Fuente != Fuentes.Principal) // sin ella, el formato es el de siempre
            {
                s += SEP + c.Fuente;
            }
            return Encoding.UTF8.GetBytes(s);
        }

        public static Concesion Deserializar(byte[] b)
        {
            string[] p = Encoding.UTF8.GetString(b).Split(SEP);
            return new Concesion(p[0], p[1], p[2], p[3],
                DateTimeOffset.FromUnixTimeMilliseconds(long.Parse(p[4])),
                DateTimeOffset.FromUnixTimeMilliseconds(long.Parse(p[5])), p.Length > 6 ? p[6] : Fuentes.Principal);
        }

        public static byte[] Empaquetar(byte[] nonce, byte[] aad, byte[] ciphertext)
        {
            var buf = new byte[nonce.Length + 2 + aad.Length + ciphertext.Length];
            int o = 0;
            Buffer.BlockCopy(nonce, 0, buf, o, nonce.Length);
            o += nonce.Length;
            BinaryPrimitives.WriteUInt16BigEndian(buf.AsSpan(o), (ushort)aad.Length);
            o += 2;
            Buffer.BlockCopy(aad, 0, buf, o, aad.Length);
            o += aad.Length;
            Buffer.BlockCopy(ciphertext, 0, buf, o, ciphertext.Length);
            return buf;
        }

        public readonly record struct Desempaquetado(byte[] Nonce, byte[] Aad, byte[] Ciphertext);

        public static Desempaquetado Desempaquetar(byte[] raw)
        {
            var nonce = new byte[12];
            Buffer.BlockCopy(raw, 0, nonce, 0, 12);
            int aadLen = BinaryPrimitives.ReadUInt16BigEndian(raw.AsSpan(12));
            var aad = new byte[aadLen];
            Buffer.BlockCopy(raw, 14, aad, 0, aadLen);
            var ct = new byte[raw.Length - 14 - aadLen];
            Buffer.BlockCopy(raw, 14 + aadLen, ct, 0, ct.Length);
            return new Desempaquetado(nonce, aad, ct);
        }
    }

    /// <summary>
    /// Adaptador Control-Out de <see cref="IListaRevocacion"/> sobre <b>Valkey</b> (HAB-07):
    /// guarda el instante de corte (epochMillis) por empresa y por (empresa, usuario). El corte es
    /// <b>monotono</b> (solo sube). Revocar es O(1) y la propagacion es inmediata (GO-18, &lt; 5 s).
    /// </summary>
    public sealed class ListaRevocacionValkey : IListaRevocacion
    {
        private const string SEP = "\u001f";

        private readonly IDatabase _db;
        private readonly string _prefijo;

        public ListaRevocacionValkey(IDatabase db, string prefijo)
        {
            _db = db;
            _prefijo = prefijo;
        }

        public void RevocarEmpresa(string empresa, DateTimeOffset cuando) => SubirCorte(ClaveEmpresa(empresa), cuando);

        public void RevocarUsuario(string empresa, string usuarioFinal, DateTimeOffset cuando) =>
            SubirCorte(ClaveUsuario(empresa, usuarioFinal), cuando);

        public DateTimeOffset? RevocadoEmpresa(string empresa) => Leer(ClaveEmpresa(empresa));

        public DateTimeOffset? RevocadoUsuario(string empresa, string usuarioFinal) =>
            Leer(ClaveUsuario(empresa, usuarioFinal));

        private void SubirCorte(string clave, DateTimeOffset cuando)
        {
            DateTimeOffset? actual = Leer(clave);
            if (actual is null || cuando > actual.Value)
            {
                _db.StringSet(clave, cuando.ToUnixTimeMilliseconds());
            }
        }

        private DateTimeOffset? Leer(string clave)
        {
            RedisValue v = _db.StringGet(clave);
            return v.IsNull ? null : DateTimeOffset.FromUnixTimeMilliseconds((long)v);
        }

        private string ClaveEmpresa(string empresa) => _prefijo + "empresa:" + empresa;

        private string ClaveUsuario(string empresa, string usuarioFinal) =>
            _prefijo + "usuario:" + empresa + SEP + usuarioFinal;
    }
}
