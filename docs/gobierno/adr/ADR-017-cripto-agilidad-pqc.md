# ADR-017 · Cripto-agilidad y preparación post-cuántica (PQC)

| Campo | Valor |
| --- | --- |
| Estado | **Propuesta** — **PoC validado** (ML-DSA/ML-KEM en .NET 10, 2026-12-12) · Fase 0 · G2 |
| Fecha | 2026-12-12 |
| Decisores | Arquitectura + Seguridad |
| Nivel de IA | A2 (IA redacta; humano decide y certifica) |
| Relacionado | [ADR-015 GO-SYM-1](ADR-015-go-crypto-perfil-simetrico.md) · [ADR-016 OpenBao](ADR-016-gestor-secretos-openbao.md) · [D2 llaves](../diseno/D2-modelo-datos.md) · lab [`pqc-smoke`](../../../labs/pqc-smoke/README.md) |

## Contexto

Diciembre 2026 marcó un giro de **política**: el **2 de diciembre de 2026** agencias de EE. UU. (NSA) pidieron **acelerar la migración PQC "de inmediato"**, tras que varias empresas de IA —**incluida Anthropic**— revelaran que modelos de IA ayudaron a desarrollar un **ataque teórico de criptoanálisis** sobre las matemáticas de **algunos** estándares. **Matices importantes:** (a) **no** existe aún un computador cuántico criptográficamente relevante (CRQC); (b) Anthropic y OpenAI señalaron que sus hallazgos **no** afectan a los estándares de NIST; (c) es **criptoanálisis asistido por IA**, no un hito de hardware cuántico. Aun así, sube la urgencia por dos vías que **sí** nos aplican:

- **Harvest-now, decrypt-later (HNDL):** datos capturados hoy, descifrados mañana. SGA2 custodia datos de **confidencialidad larga** (credenciales, auditoría, índices ciegos).
- **Mandatos:** NIST publicó **FIPS 203/204/205** (ago-2024); **NIST IR 8547** (oct-2026) plantea **deprecar RSA/ECC tras 2030**; órdenes ejecutivas/OMB fijan plazos federales ~2030–2031.

## Decisión

Adoptar **cripto-agilidad** en `go-crypto` (módulo independiente, ver [su README](../../../modules/go-crypto/README.md)) y una **postura híbrida** para la parte asimétrica. **No** reescribir lo simétrico.

| Capa | Estado cuántico | Decisión |
| --- | --- | --- |
| **Simétrico** (AES-256-GCM, HMAC-SHA-256, SHA-256) | **Ya resistente** (Grover solo reduce AES-256 a ~128 bits PQ) | **Sin cambios.** Mantener **AES-256** (no 128) |
| **Firmas** (licencias Ed25519, anclas de auditoría) | Vulnerable | **Híbrido Ed25519 + ML-DSA-65** (FIPS 204) |
| **Establecimiento de clave / KEM** (TLS, federaciones) | Vulnerable | **Híbrido X25519 + ML-KEM-768** (FIPS 203) |
| **Envelope de la KEK** (OpenBao Transit) | Depende del wrap | **Wrap simétrico** (no RSA/ECC); seguir el soporte PQC de OpenBao Transit |

**Cripto-agilidad (el corazón de la decisión):**
- **Identificador de algoritmo (`algId`) + versión de perfil** en todo objeto cripto (concesión, token, licencia, registro), con un **registro de algoritmos** permitidos.
- **Rotación de primitivas sin migrar datos**: el *envelope* permite **re-envolver** sin descifrar el dato.
- **Híbrido por defecto** en firmas y KEM: el componente **clásico** protege si la matemática **PQC** falla (relevante ante el criptoanálisis asistido por IA), y el **PQC** protege ante el cuántico. Doble cobertura.
- Parámetros **conservadores**: **ML-KEM-768**, **ML-DSA-65**; SLH-DSA (FIPS 205) como respaldo hash-based donde la plataforma lo soporte.

## Validación (PoC, 2026-12-12)

Corrida en **.NET 10** (PQC nativo), lab [`pqc-smoke`](../../../labs/pqc-smoke/README.md):

- **ML-DSA-65** (FIPS 204): firma/verifica y **rechaza** mensaje alterado — ✅
- **ML-KEM-768** (FIPS 203): encapsula/decapsula con **secreto coincidente** — ✅
- **SLH-DSA** (FIPS 205): no soportado en Windows CNG; sí en **OpenSSL 3.5+/Linux (CI)** — ⚠️

**Cross-platform:** .NET ≥ 10 trae PQC nativo; **Java** necesita **JDK 24** (JEP 496/497) o **BouncyCastle** sobre JDK 21 (nuestro toolchain actual). Se exige paridad de `algId`/formato, no de implementación.

**Java (2026-12-29):** `GoPqc` implementado en JDK 21 con **BouncyCastle 1.87**. Interoperabilidad comprobada en los dos sentidos con vectores compartidos (`modules/go-crypto/vectors/go-pqc-1-vectors.json`): misma semilla → misma SPKI, firma ML-DSA-65 cruzada y secreto ML-KEM-768 cruzado — ✅. El estado de este ADR no cambia: sigue siendo decisión humana.

## Consecuencias

**Positivas:** cumple los mandatos (2030–2031) con margen; **HNDL** cubierto para datos de larga vida; el **híbrido** cubre tanto el riesgo cuántico como el de un fallo en la matemática PQC; agilidad = cambiar de primitiva sin reingeniería.

**Negativas / costos:** firmas y llaves **más grandes** (ML-DSA-65 ≈ 3.3 KB vs 64 B de Ed25519) → impacto en tamaño de licencias/tokens; exige **toolchain moderno** (.NET 10 / JDK 24 o BouncyCastle); **OpenBao Transit PQC** aún en camino (ADR-016). Se mitiga con agilidad + híbrido + parámetros conservadores.

## Alternativas consideradas

| Alternativa | Por qué no |
| --- | --- |
| **Esperar al CRQC** | HNDL y los mandatos exigen actuar ya; migrar lleva años |
| **PQC puro (sin clásico)** | El criptoanálisis asistido por IA sobre PQC aconseja **no** apostar todo a PQC: el híbrido cubre ambos frentes |
| **Solo clásico** | Deja los datos de larga vida expuestos a HNDL |

## Referencias

- NSA (02-dic-2026): aviso de aceleración PQC — vía [The Register](https://www.theregister.com/security/2026/12/02/nsa-pushes-post-quantum-cryptography-but-quantum-computers-not-the-cause/).
- NIST PQC (FIPS 203/204/205; IR 8547) — [csrc.nist.gov](https://csrc.nist.gov/projects/post-quantum-cryptography).

---
*ADR-017 (propuesta, PoC validado). Cripto-agilidad + híbrido clásico/PQC; simétrico intacto (AES-256). ML-KEM-768 / ML-DSA-65 probados en .NET 10. Asistido por IA (A2); lo deciden ARQ y SEG (rol ≠ autor).*
