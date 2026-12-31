using System.Security.Cryptography;
using System.Text;

// Smoke test PQC con las primitivas NATIVAS de .NET 10 (FIPS 203/204/205).
// Prueba que la plataforma puede firmar/verificar (ML-DSA, SLH-DSA) y encapsular
// (ML-KEM) — los algoritmos que SGA2 necesita para su parte asimetrica.

Console.WriteLine($"Runtime .NET {Environment.Version}");
int fail = 0;

// --- ML-DSA (FIPS 204) : firmas (p.ej. licencias, anclas de auditoria) ---
if (MLDsa.IsSupported)
{
    using var dsa = MLDsa.GenerateKey(MLDsaAlgorithm.MLDsa65);
    var msg = Encoding.UTF8.GetBytes("licencia-SGA2:empresa-a");
    var sig = dsa.SignData(msg);
    bool ok = dsa.VerifyData(msg, sig);
    bool tampered = dsa.VerifyData(Encoding.UTF8.GetBytes("licencia-ALTERADA"), sig);
    Console.WriteLine($"[ML-DSA-65]  firma={sig.Length}B  verify={ok}  verify(alterada)={tampered}");
    if (!ok || tampered) fail++;
}
else Console.WriteLine("[ML-DSA]  no soportado en esta plataforma");

// --- ML-KEM (FIPS 203) : encapsulado de clave (establecimiento de secreto) ---
if (MLKem.IsSupported)
{
    using var kem = MLKem.GenerateKey(MLKemAlgorithm.MLKem768);
    kem.Encapsulate(out byte[] ciphertext, out byte[] secretoA);
    byte[] secretoB = kem.Decapsulate(ciphertext);
    bool coincide = CryptographicOperations.FixedTimeEquals(secretoA, secretoB);
    Console.WriteLine($"[ML-KEM-768] ct={ciphertext.Length}B  secreto={secretoA.Length}B  coincide={coincide}");
    if (!coincide) fail++;
}
else Console.WriteLine("[ML-KEM]  no soportado en esta plataforma");

// --- SLH-DSA (FIPS 205) : firmas hash-based (respaldo conservador) ---
if (SlhDsa.IsSupported)
{
    using var slh = SlhDsa.GenerateKey(SlhDsaAlgorithm.SlhDsaSha2_128s);
    var msg = Encoding.UTF8.GetBytes("ancla-auditoria");
    var sig = slh.SignData(msg);
    Console.WriteLine($"[SLH-DSA-128s] firma={sig.Length}B  verify={slh.VerifyData(msg, sig)}");
}
else Console.WriteLine("[SLH-DSA]  no soportado en esta plataforma");

Console.WriteLine(fail == 0 ? "\nPQC smoke OK" : $"\nPQC smoke FAIL ({fail})");
return fail;
