using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Jofrantoba.Go.Crypto;

// Conformidad de go-crypto:
//  (A) PARIDAD simetrica: reproduce los vectores de referencia (Java) o rompe (exit 1).
//  (C) INTEROPERABILIDAD PQC: misma clave que Java y verifica/abre lo que Java firmo/encapsulo.
//  (B) SMOKE PQC: ML-DSA / ML-KEM nativos de .NET 10 (cripto-agilidad, ADR-017).
// Uso: dotnet run [ruta-vectores]

string path = args.Length > 0 ? args[0] : "../vectors/go-sym-1-vectors.json";
int fail = 0, pending = 0, ok = 0, omitidos = 0;

// ---------- (A) Paridad simetrica GO-SYM-1 ----------
Console.WriteLine("== Paridad simetrica (GO-SYM-1) ==");
if (!File.Exists(path))
{
    Console.Error.WriteLine($"  no encuentro {path}");
    fail++;
}
else
{
    using var doc = JsonDocument.Parse(File.ReadAllText(path));
    var root = doc.RootElement;

    foreach (var v in root.GetProperty("aead").EnumerateArray())
    {
        string id = v.GetProperty("id").GetString()!;
        var key = GoSym1.FromHex(v.GetProperty("key_hex").GetString()!);
        var nonce = GoSym1.FromHex(v.GetProperty("nonce_hex").GetString()!);
        var aad = GoSym1.FromHex(v.GetProperty("aad_hex").GetString()!);
        var pt = GoSym1.FromHex(v.GetProperty("plaintext_hex").GetString()!);

        var sealed_ = GoSym1.Seal(key, nonce, aad, pt);
        if (GoSym1.ToHex(GoSym1.Open(key, nonce, aad, sealed_)) != GoSym1.ToHex(pt)) { Console.Error.WriteLine($"  [FAIL] {id} round-trip"); fail++; continue; }

        string got = GoSym1.ToHex(sealed_);
        string exp = v.GetProperty("esperado_ciphertag_hex").GetString()!;
        if (exp == "GENERAR") { Console.Error.WriteLine($"  [PEND] {id}: corre la referencia Java (mvn test)"); pending++; }
        else if (got != exp) { Console.Error.WriteLine($"  [FAIL] {id} AEAD divergente"); fail++; }
        else { Console.WriteLine($"  [OK]   {id} AEAD"); ok++; }
    }

    foreach (var v in root.GetProperty("aead_envelope").EnumerateArray())
    {
        string id = v.GetProperty("id").GetString()!;
        string kid = v.GetProperty("kid").GetString()!;
        var key = GoSym1.FromHex(v.GetProperty("key_hex").GetString()!);
        var nonce = GoSym1.FromHex(v.GetProperty("nonce_hex").GetString()!);
        var aad = Encoding.UTF8.GetBytes(v.GetProperty("aad_utf8").GetString()!);
        var pt = GoSym1.FromHex(v.GetProperty("plaintext_hex").GetString()!);

        var sobre = GoSym1.SellarSobreConNonce(kid, key, nonce, aad, pt);
        if (GoSym1.KidDe(sobre) != kid) { Console.Error.WriteLine($"  [FAIL] {id} kid"); fail++; continue; }
        if (GoSym1.ToHex(GoSym1.AbrirSobre(sobre, key, aad)) != GoSym1.ToHex(pt)) { Console.Error.WriteLine($"  [FAIL] {id} round-trip sobre"); fail++; continue; }

        string exp = v.GetProperty("esperado_sobre").GetString()!;
        if (exp == "GENERAR") { Console.Error.WriteLine($"  [PEND] {id}: corre la referencia Java (mvn test)"); pending++; }
        else if (sobre != exp) { Console.Error.WriteLine($"  [FAIL] {id} sobre divergente"); fail++; }
        else { Console.WriteLine($"  [OK]   {id} sobre"); ok++; }
    }

    foreach (var v in root.GetProperty("blind_index").EnumerateArray())
    {
        string id = v.GetProperty("id").GetString()!;
        var key = GoSym1.FromHex(v.GetProperty("key_hex").GetString()!);
        var input = Encoding.UTF8.GetBytes(v.GetProperty("input_utf8").GetString()!);
        string got = GoSym1.ToHex(GoSym1.BlindIndex(key, input));
        string exp = v.GetProperty("esperado_hex").GetString()!;
        if (exp == "GENERAR") { Console.Error.WriteLine($"  [PEND] {id}: corre la referencia Java (mvn test)"); pending++; }
        else if (got != exp) { Console.Error.WriteLine($"  [FAIL] {id} blind index divergente"); fail++; }
        else { Console.WriteLine($"  [OK]   {id} blind index"); ok++; }
    }

    // ---------- (A2) Conformidad NEGATIVA (comportamiento, GO-13) ----------
    Console.WriteLine("\n== Conformidad negativa (rechazos simetricos) ==");
    var ng = root.GetProperty("negativos");
    string kidN = ng.GetProperty("kid").GetString()!;
    var keyN = GoSym1.FromHex(ng.GetProperty("key_hex").GetString()!);
    var keyMala = GoSym1.FromHex(ng.GetProperty("key_malo_hex").GetString()!);
    var nonceN = GoSym1.FromHex(ng.GetProperty("nonce_hex").GetString()!);
    var aadN = Encoding.UTF8.GetBytes(ng.GetProperty("aad_utf8").GetString()!);
    var aadMala = Encoding.UTF8.GetBytes(ng.GetProperty("aad_alterada_utf8").GetString()!);
    var ptN = GoSym1.FromHex(ng.GetProperty("plaintext_hex").GetString()!);
    string sobreN = GoSym1.SellarSobreConNonce(kidN, keyN, nonceN, aadN, ptN);

    bool DebeFallar(string etiqueta, Action acc)
    {
        try { acc(); Console.Error.WriteLine($"  [FAIL] {etiqueta}: NO fallo (debia)"); fail++; return false; }
        catch { Console.WriteLine($"  [OK]   {etiqueta}: rechazado"); ok++; return true; }
    }

    DebeFallar("aad-alterada", () => GoSym1.AbrirSobre(sobreN, keyN, aadMala));
    DebeFallar("llave-mala", () => GoSym1.AbrirSobre(sobreN, keyMala, aadN));
    var partes = sobreN.Split('.');
    var ctChars = partes[3].ToCharArray();
    ctChars[ctChars.Length - 1] = ctChars[ctChars.Length - 1] == 'A' ? 'B' : 'A';
    partes[3] = new string(ctChars);
    string sobreAlt = string.Join(".", partes);
    DebeFallar("ct-alterado", () => GoSym1.AbrirSobre(sobreAlt, keyN, aadN));
    DebeFallar("sobre-malformado", () => GoSym1.AbrirSobre(ng.GetProperty("sobre_malformado").GetString()!, keyN, aadN));

    var biA = GoSym1.ToHex(GoSym1.BlindIndex(keyN, Encoding.UTF8.GetBytes(ng.GetProperty("bi_input_a_utf8").GetString()!)));
    var biB = GoSym1.ToHex(GoSym1.BlindIndex(keyN, Encoding.UTF8.GetBytes(ng.GetProperty("bi_input_b_utf8").GetString()!)));
    if (biA != biB) { Console.WriteLine("  [OK]   blind-index-avalancha: difieren"); ok++; }
    else { Console.Error.WriteLine("  [FAIL] blind-index-avalancha: iguales"); fail++; }

    if (GoSym1.ToHex(GoSym1.AbrirSobre(sobreN, keyN, aadN)) == GoSym1.ToHex(ptN)) { Console.WriteLine("  [OK]   control-positivo: abre"); ok++; }
    else { Console.Error.WriteLine("  [FAIL] control-positivo: no abre"); fail++; }
}

// ---------- (B) Smoke PQC (cripto-agilidad) ----------
Console.WriteLine("\n== Smoke PQC (ADR-017) ==");
if (GoPqc.FirmaDisponible)
{
    using var k = GoPqc.GenerarClaveFirma(GoPqc.FirmaMlDsa65);
    var pub = k.ClavePublicaSpki();
    var msg = Encoding.UTF8.GetBytes("licencia-SGA2:empresa-a");
    var sig = k.Firmar(msg);
    bool good = GoPqc.Verificar(GoPqc.FirmaMlDsa65, pub, msg, sig);
    bool bad = GoPqc.Verificar(GoPqc.FirmaMlDsa65, pub, Encoding.UTF8.GetBytes("ALTERADA"), sig);
    Console.WriteLine($"  [ML-DSA-65]  pub={pub.Length}B firma={sig.Length}B verify={good} verify(alterada)={bad}");
    if (!good || bad) fail++;
}
else Console.WriteLine("  [ML-DSA]  no soportado en esta plataforma");

if (GoPqc.KemDisponible)
{
    using var k = GoPqc.GenerarClaveKem(GoPqc.KemMlKem768);
    var pub = k.ClaveEncapsulacionSpki();
    var (ct, secretoA) = GoPqc.Encapsular(GoPqc.KemMlKem768, pub);
    var secretoB = k.Decapsular(ct);
    bool match = CryptographicOperations.FixedTimeEquals(secretoA, secretoB);
    Console.WriteLine($"  [ML-KEM-768] ct={ct.Length}B secreto={secretoA.Length}B coincide={match}");
    if (!match) fail++;
}
else Console.WriteLine("  [ML-KEM]  no soportado en esta plataforma");

// ---------- (C) Interoperabilidad PQC Java <-> .NET ----------
Console.WriteLine("\n== Interoperabilidad PQC (Java <-> .NET) ==");
string pathPqc = Path.Combine(Path.GetDirectoryName(path)!, "go-pqc-1-vectors.json");
// .NET 10 no implementa ML-DSA/ML-KEM en macOS. Solo con GO_CONFORMIDAD_SIN_PQC=1, y solo si la plataforma no los
// soporta, la parte PQC se omite en vez de fallar: donde hay PQC se exige siempre, tenga o no la variable.
bool sinPqcEnPlataforma = !GoPqc.FirmaDisponible || !GoPqc.KemDisponible;
if (sinPqcEnPlataforma && Environment.GetEnvironmentVariable("GO_CONFORMIDAD_SIN_PQC") == "1")
{
    Console.WriteLine("  [OMITIDO] sin PQC en la plataforma (GO_CONFORMIDAD_SIN_PQC=1): se certifica en Linux y Windows");
    omitidos++;
}
else if (sinPqcEnPlataforma || !File.Exists(pathPqc))
{
    Console.Error.WriteLine("  [FAIL] sin PQC en la plataforma o sin " + pathPqc);
    fail++;
}
else
{
    var raiz = JsonNode.Parse(File.ReadAllText(pathPqc))!;
    var f = raiz["firma"]!;
    var m = raiz["kem"]!;
    bool genero = false;
    bool Pendiente(JsonNode n, string campo) => (string)n[campo]! == "GENERAR";
    byte[] Hex(JsonNode n, string campo) => GoSym1.FromHex((string)n[campo]!);
    void Comprobar(string que, Func<bool> prueba)
    {
        bool bien;
        try { bien = prueba(); } catch (Exception e) { bien = false; Console.Error.WriteLine("  " + e.Message); }
        if (bien) { Console.WriteLine("  [OK]   " + que); ok++; } else { Console.Error.WriteLine("  [FAIL] " + que); fail++; }
    }

    var msgV = Encoding.UTF8.GetBytes((string)f["mensaje_utf8"]!);
    using var dsa = MLDsa.ImportMLDsaPrivateSeed(MLDsaAlgorithm.MLDsa65, Hex(f, "semilla_hex"));
    using var kem = MLKem.ImportPrivateSeed(MLKemAlgorithm.MLKem768, Hex(m, "semilla_hex"));
    if (Pendiente(f, "spki_hex") || Pendiente(f, "firma_java_hex") || Pendiente(m, "ciphertext_java_hex"))
    {
        Console.Error.WriteLine("  [PEND] corre la referencia Java (mvn test)");
        pending++;
    }
    else
    {
        if (Pendiente(f, "firma_dotnet_hex"))
        {
            f["firma_dotnet_hex"] = GoSym1.ToHex(dsa.SignData(msgV));
            genero = true;
        }
        if (Pendiente(m, "ciphertext_dotnet_hex"))
        {
            var (ctN, secN) = GoPqc.Encapsular(GoPqc.KemMlKem768, Hex(m, "spki_hex"));
            m["ciphertext_dotnet_hex"] = GoSym1.ToHex(ctN);
            m["secreto_dotnet_hex"] = GoSym1.ToHex(secN);
            genero = true;
        }
        Comprobar("ML-DSA-65  misma semilla, misma SPKI", () =>
            GoSym1.ToHex(dsa.ExportSubjectPublicKeyInfo()) == (string)f["spki_hex"]!);
        Comprobar("ML-KEM-768 misma semilla, misma SPKI", () =>
            GoSym1.ToHex(kem.ExportSubjectPublicKeyInfo()) == (string)m["spki_hex"]!);
        foreach (var de in new[] { "java", "dotnet" })
        {
            Comprobar($"ML-DSA-65  firma de {de}", () =>
                GoPqc.Verificar(GoPqc.FirmaMlDsa65, Hex(f, "spki_hex"), msgV, Hex(f, $"firma_{de}_hex")));
            Comprobar($"ML-KEM-768 encapsulado de {de}", () =>
                GoSym1.ToHex(kem.Decapsulate(Hex(m, $"ciphertext_{de}_hex"))) == (string)m[$"secreto_{de}_hex"]!);
        }
        if (genero)
        {
            File.WriteAllText(pathPqc, raiz.ToJsonString(new JsonSerializerOptions
            {
                WriteIndented = true,
                Encoder = System.Text.Encodings.Web.JavaScriptEncoder.UnsafeRelaxedJsonEscaping
            }).ReplaceLineEndings("\n") + "\n");
            Console.WriteLine("  .NET genero su seccion: repite mvn test para que Java la verifique");
        }
    }
}

Console.WriteLine($"\nRESUMEN -> OK={ok} PEND={pending} FAIL={fail}" + (omitidos > 0 ? $" OMITIDO={omitidos}" : ""));
if (fail > 0) return 1;
if (pending > 0) { Console.Error.WriteLine("Simetrico pendiente: corre la referencia Java (mvn test) y reintenta."); return 2; }
Console.WriteLine(omitidos > 0 ? "Conformidad OK (solo simetrico: PQC omitida en esta plataforma)." : "Conformidad OK (simetrico + PQC).");
return 0;
