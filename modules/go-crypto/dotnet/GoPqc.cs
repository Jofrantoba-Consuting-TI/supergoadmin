using System.Security.Cryptography;

namespace Jofrantoba.Go.Crypto
{
    /// <summary>
    /// Fachada PQC con cripto-agilidad (ADR-017): firmas ML-DSA (FIPS 204) y
    /// encapsulado ML-KEM (FIPS 203), seleccionados por <c>algId</c>. Las claves
    /// publicas se intercambian como SPKI (DER) para no acoplar el contrato a tipos BCL.
    /// </summary>
    public static class GoPqc
    {
        public const string FirmaMlDsa65 = "ML-DSA-65";
        public const string KemMlKem768 = "ML-KEM-768";

        public static bool FirmaDisponible => MLDsa.IsSupported;
        public static bool KemDisponible => MLKem.IsSupported;

        // ---------- Firmas (FIPS 204) ----------

        public sealed class ClaveFirma : IDisposable
        {
            private readonly MLDsa _k;
            internal ClaveFirma(MLDsa k) => _k = k;
            public byte[] ClavePublicaSpki() => _k.ExportSubjectPublicKeyInfo();
            public byte[] Firmar(byte[] mensaje) => _k.SignData(mensaje);
            public void Dispose() => _k.Dispose();
        }

        public static ClaveFirma GenerarClaveFirma(string algId = FirmaMlDsa65)
        {
            if (algId != FirmaMlDsa65) throw new NotSupportedException($"algId firma no soportado: {algId}");
            return new ClaveFirma(MLDsa.GenerateKey(MLDsaAlgorithm.MLDsa65));
        }

        public static bool Verificar(string algId, byte[] clavePublicaSpki, byte[] mensaje, byte[] firma)
        {
            if (algId != FirmaMlDsa65) throw new NotSupportedException($"algId firma no soportado: {algId}");
            using var pub = MLDsa.ImportSubjectPublicKeyInfo(clavePublicaSpki);
            return pub.VerifyData(mensaje, firma);
        }

        // ---------- KEM (FIPS 203) ----------

        public sealed class ClaveKem : IDisposable
        {
            private readonly MLKem _k;
            internal ClaveKem(MLKem k) => _k = k;
            public byte[] ClaveEncapsulacionSpki() => _k.ExportSubjectPublicKeyInfo();
            public byte[] Decapsular(byte[] ciphertext) => _k.Decapsulate(ciphertext);
            public void Dispose() => _k.Dispose();
        }

        public static ClaveKem GenerarClaveKem(string algId = KemMlKem768)
        {
            if (algId != KemMlKem768) throw new NotSupportedException($"algId KEM no soportado: {algId}");
            return new ClaveKem(MLKem.GenerateKey(MLKemAlgorithm.MLKem768));
        }

        /// <summary>Encapsula contra la clave publica del par; devuelve (ciphertext, secreto compartido).</summary>
        public static (byte[] ciphertext, byte[] secreto) Encapsular(string algId, byte[] claveEncapsulacionSpki)
        {
            if (algId != KemMlKem768) throw new NotSupportedException($"algId KEM no soportado: {algId}");
            using var pub = MLKem.ImportSubjectPublicKeyInfo(claveEncapsulacionSpki);
            pub.Encapsulate(out byte[] ciphertext, out byte[] secreto);
            return (ciphertext, secreto);
        }
    }
}
