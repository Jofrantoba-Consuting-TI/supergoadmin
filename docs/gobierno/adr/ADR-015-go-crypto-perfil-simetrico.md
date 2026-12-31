# ADR-015 · `go-crypto` — perfil criptográfico simétrico GO-SYM-1

| Campo | Valor |
| --- | --- |
| Estado | **Propuesta** (Fase 0 · G2) — pendiente de revisión ARQ + SEG (C-3) |
| Fecha | 2026-12-12 |
| Decisores | Arquitectura + Seguridad |
| Nivel de IA | A2 (IA redacta; humano decide y certifica) |
| Relacionado | GO-SPEC v0.1 §9; TO-BE §4 |

## Contexto

GO cifra y verifica **en cada login y en cada resolución de concesión**, siempre en el servidor (misma parte de confianza cifra y descifra). Necesita **alto rendimiento**, **confidencialidad + integridad** y **búsquedas deterministas** (reemplazo del AS-IS "encriptar la clave pública para buscarla", H-02/H-07). El AS-IS usaba "cualquier algoritmo" sin custodia de llaves y hexadecimal como falsa "integridad". Además, las concesiones **deben ser intercambiables entre SDK Java y .NET**.

## Decisión

Adoptar el perfil **GO-SYM-1** como único perfil criptográfico del producto:

| Función | Primitiva | Parámetros |
| --- | --- | --- |
| Cifrado autenticado (concesiones, descriptores, secretos) | **AES-256-GCM** | nonce 96 bits CSPRNG · tag 128 · **AAD obligatorio** |
| Alt. anti-reuso de nonce / sin AES-NI | AES-256-GCM-SIV · ChaCha20-Poly1305 | según plataforma |
| Búsqueda determinista (índice ciego) | **HMAC-SHA-256** | llave dedicada de 256 bits |
| Derivación de subllaves por propósito | **HKDF-SHA-256** | `info="go/v1/<propósito>/<empresa>"` |
| Envoltura de llaves (cifrado envolvente) | KMS/HSM/OpenBao Transit (AES-KW/GCM) | la llave maestra nunca sale del módulo |
| Tokens de sesión/concesión | 256 bits CSPRNG, opacos | el servidor guarda solo `HMAC(token)` |
| Contraseñas lógicas | **Argon2id** | m=19 MiB, t=2, p=1 (mínimo OWASP) |
| Transporte | **TLS 1.3** | mínimo TLS 1.2 con suites AEAD |

**Formato del sobre:** `v1.<kid>.<nonce_b64url>.<cifrado_y_tag_b64url>`, `AAD = "go/v1|"+empresa+"|"+tipo+"|"+id`. `kid` permite **rotación sin interrupción**. **Base64url**, no hexadecimal.

**Reglas normativas:** se adoptan `SYM-01…SYM-12` (TO-BE §4.8) como obligatorias.

**Implementación:** una librería `go-crypto` por lenguaje — Java (JCA/`KDF` de JDK 25 o **Google Tink**) y C# (`System.Security.Cryptography`: `AesGcm`, `HMACSHA256`, `HKDF`) — **validadas con los mismos vectores de prueba** (Wycheproof/NIST) para garantizar concesiones intercambiables.

## Consecuencias

**Positivas:** rendimiento (AES-NI); confidencialidad + integridad en una operación (AEAD); búsquedas sin filtrar patrones (HMAC); rotación por `kid`; margen post-cuántico de AES-256; corrige H-02 y H-07; habilita interoperabilidad Java↔.NET verificable.

**Negativas / costos:** exige **custodia de llaves** (KMS/HSM/OpenBao) y disciplina de rotación (una llave AES-GCM **no debe** superar 2³² cifrados con nonce aleatorio → rotación por volumen); paridad de vectores entre lenguajes es trabajo de QA; Tink no cubre .NET (se usa la librería nativa con vectores compartidos).

## Alternativas consideradas

| Alternativa | Por qué no |
| --- | --- |
| Asimétrico (RSA/ECC) para todo | Innecesario (una sola parte de confianza), órdenes de magnitud más lento, expuesto post-cuántico. Lo asimétrico se reserva para TLS, **firmas/licencias Ed25519** (no repudio) |
| Cifrado determinista para buscar (AES-SIV) por defecto | Solo si hay que **recuperar** el valor; para buscar basta HMAC (menos superficie) |
| Algoritmo/implementación propia (como el AS-IS) | Prohibido por `SYM-01`/`SYM-11`: solo bibliotecas estándar revisadas |

## Cumplimiento

Satisface `GO-17` (GO-SPEC) y las reglas `SYM-*`. Verificación: 100 % de vectores compartidos y prueba cruzada de concesiones Java↔.NET (criterio **AC-G1-03**).

---
*ADR-015 (propuesta). Perfil simétrico único GO-SYM-1 para todo el producto. Asistido por IA (A2); lo deciden y certifican Arquitectura y Seguridad (rol ≠ autor).*
