using System;
using System.Security.Cryptography;

namespace Jofrantoba.Go.Crypto
{
    /// <summary>
    /// Perfil criptografico GO-SYM-1 (subconjunto de INC-01), paridad con la impl Java.
    /// <list type="bullet">
    ///   <item>Seal/Open: AES-256-GCM, tag de 128 bits. Salida de Seal = ciphertext || tag(16).</item>
    ///   <item>BlindIndex: HMAC-SHA-256 (indice ciego deterministico).</item>
    /// </list>
    /// </summary>
    public static class GoSym1
    {
        private const int TagBytes = 16;

        public static byte[] Seal(byte[] key32, byte[] nonce12, byte[]? aad, byte[] plaintext)
        {
            using var gcm = new AesGcm(key32, TagBytes);
            var ct = new byte[plaintext.Length];
            var tag = new byte[TagBytes];
            gcm.Encrypt(nonce12, plaintext, ct, tag, aad);
            var outp = new byte[ct.Length + TagBytes];
            Buffer.BlockCopy(ct, 0, outp, 0, ct.Length);
            Buffer.BlockCopy(tag, 0, outp, ct.Length, TagBytes);
            return outp;
        }

        public static byte[] Open(byte[] key32, byte[] nonce12, byte[]? aad, byte[] sealed_)
        {
            using var gcm = new AesGcm(key32, TagBytes);
            var ctLen = sealed_.Length - TagBytes;
            var ct = new byte[ctLen];
            var tag = new byte[TagBytes];
            Buffer.BlockCopy(sealed_, 0, ct, 0, ctLen);
            Buffer.BlockCopy(sealed_, ctLen, tag, 0, TagBytes);
            var pt = new byte[ctLen];
            gcm.Decrypt(nonce12, ct, tag, pt, aad);
            return pt;
        }

        public static byte[] BlindIndex(byte[] key, byte[] input)
        {
            using var h = new HMACSHA256(key);
            return h.ComputeHash(input);
        }

        // --- Formato de sobre (ADR-015): v1.<kid>.<nonce_b64url>.<ciphertag_b64url> ---

        private const string Prefijo = "v1";

        /// <summary>Sella en el sobre versionado de GO con nonce aleatorio.</summary>
        public static string SellarSobre(string kid, byte[] key32, byte[]? aad, byte[] plaintext)
            => SellarSobreConNonce(kid, key32, RandomNumberGenerator.GetBytes(12), aad, plaintext);

        /// <summary>Variante determinista (nonce explicito): para vectores. No reutilizar nonce por llave.</summary>
        public static string SellarSobreConNonce(string kid, byte[] key32, byte[] nonce12, byte[]? aad, byte[] plaintext)
        {
            if (string.IsNullOrEmpty(kid) || kid.Contains('.'))
                throw new ArgumentException("kid invalido (no vacio, sin '.')");
            var ct = Seal(key32, nonce12, aad, plaintext);
            return $"{Prefijo}.{kid}.{B64U(nonce12)}.{B64U(ct)}";
        }

        public static byte[] AbrirSobre(string sobre, byte[] key32, byte[]? aad)
        {
            var p = sobre.Split('.');
            if (p.Length != 4 || p[0] != Prefijo || p[1].Length == 0)
                throw new FormatException("sobre GO-SYM-1 malformado");
            return Open(key32, D64U(p[2]), aad, D64U(p[3]));
        }

        public static string KidDe(string sobre)
        {
            var p = sobre.Split('.');
            if (p.Length != 4 || p[0] != Prefijo || p[1].Length == 0)
                throw new FormatException("sobre GO-SYM-1 malformado");
            return p[1];
        }

        private static string B64U(byte[] b)
            => Convert.ToBase64String(b).TrimEnd('=').Replace('+', '-').Replace('/', '_');

        private static byte[] D64U(string s)
        {
            s = s.Replace('-', '+').Replace('_', '/');
            s += (s.Length % 4) switch { 2 => "==", 3 => "=", _ => "" };
            return Convert.FromBase64String(s);
        }

        public static byte[] FromHex(string hex)
        {
            var outp = new byte[hex.Length / 2];
            for (int i = 0; i < outp.Length; i++)
                outp[i] = Convert.ToByte(hex.Substring(i * 2, 2), 16);
            return outp;
        }

        public static string ToHex(byte[] b)
        {
            var sb = new System.Text.StringBuilder(b.Length * 2);
            foreach (var x in b) sb.Append(x.ToString("x2"));
            return sb.ToString();
        }
    }
}
