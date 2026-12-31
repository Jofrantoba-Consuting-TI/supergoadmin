# go-crypto (HAB-02) — módulo criptográfico independiente (cross-project)

Librería **reutilizable** de criptografía de GO, consumible por cualquier proyecto (SDK, sidecar, gateway, plano de control). Cubre lo **simétrico** (GO-SYM-1) y lo **post-cuántico** (PQC, con cripto-agilidad). No depende de ningún otro módulo de SGA2.

## Estructura

```
modules/go-crypto/
  vectors/go-sym-1-vectors.json   vectores compartidos (referencia: Java)
  vectors/go-pqc-1-vectors.json   vectores PQC cruzados: lo que firma/encapsula un lenguaje lo abre el otro
  java/         libreria Java (JDK 21): GoSym1 + GoPqc (BouncyCastle) + tests de referencia
  dotnet/       libreria .NET 10 (Jofrantoba.Go.Crypto): GoSym1 + GoPqc
  conformance/  runner .NET: paridad simetrica e interoperabilidad PQC Java<->.NET
```

## Qué ofrece

| API | Qué | Estándar |
| --- | --- | --- |
| `GoSym1.seal/open` | AES-256-GCM, salida `ciphertext‖tag(16)` | — |
| `GoSym1.sellarSobre/abrirSobre/kidDe` | **sobre** `v1.<kid>.<nonce_b64url>.<ct_b64url>` (rotación por `kid`) | [ADR-015](../../docs/gobierno/adr/ADR-015-go-crypto-perfil-simetrico.md) |
| `GoSym1.blindIndex` | HMAC-SHA-256 (índice ciego) | — |
| `GoPqc` firmas | ML-DSA-65 (`GenerarClaveFirma`/`Firmar`/`Verificar`) | FIPS 204 |
| `GoPqc` KEM | ML-KEM-768 (`GenerarClaveKem`/`Encapsular`/`Decapsular`) | FIPS 203 |

**Cripto-agilidad** ([ADR-017](../../docs/gobierno/adr/ADR-017-cripto-agilidad-pqc.md)): PQC se selecciona por **`algId`**; las claves públicas se intercambian como **SPKI** para no acoplar el contrato a tipos de plataforma.

## Gates (probados 2026-12-12)

```bash
# 1) Referencia Java: genera/valida los vectores simetricos
cd modules/go-crypto/java        && mvn test

# 2) Conformidad .NET: paridad simetrica (reproduce los vectores) + interoperabilidad PQC
cd modules/go-crypto/conformance && dotnet run -c Release
```

Resultado verificado: **paridad simétrica Java↔.NET** `gcm-1/gcm-2/bi-1/bi-2` ✅; **ML-DSA-65** (firma 3309 B, rechaza alterado) ✅; **ML-KEM-768** (secreto coincide) ✅.

**Interoperabilidad PQC** (2026-12-29): con la misma semilla ambos lenguajes producen la **misma SPKI**; .NET verifica la firma de Java y abre su encapsulado, y Java los de .NET. Java 7/7, conformidad .NET 17/17.

## Toolchain

- **.NET ≥ 10** → PQC **nativo** (BCL `MLDsa`/`MLKem`). SLH-DSA requiere OpenSSL 3.5+ (Linux/CI).
- **Java 21** → simétrico nativo; PQC con **BouncyCastle 1.87** (JDK 21 no trae ML-DSA/ML-KEM; llegan en JDK 24). El proveedor se usa por instancia y no se registra en la JVM. La paridad exigida es de **`algId`/formato (SPKI, ciphertext, firma)**, no de implementación.

## Alcance

GO-SYM-1 completo (HKDF, Argon2id, envelope/KMS) y el **híbrido clásico+PQC** (Ed25519+ML-DSA, X25519+ML-KEM) entran en incrementos siguientes, sobre esta base ágil. Llaves de los vectores: **laboratorio** (no secretos).
