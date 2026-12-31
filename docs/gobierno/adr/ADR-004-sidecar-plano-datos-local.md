# ADR-004 · Sidecar (grado G2) — plano de datos local sin secretos

| Campo | Valor |
| --- | --- |
| Estado | **Propuesta** (Fase 0 · G2) — pendiente de revisión ARQ + SEG (C-3) |
| Fecha | 2026-12-12 |
| Decisores | Arquitectura + Plano de datos |
| Nivel de IA | A2 (IA redacta; humano decide y certifica) |
| Relacionado | GO-SPEC v0.1 §8 · [D1](../diseno/D1-arquitectura-c4.md) · TO-BE §6.2; alcance RF-G2-* |

## Contexto

No toda aplicación puede o quiere **embeber el SDK (G1)**: apps en otros lenguajes (Node/Python/Go), sistemas heredados, o equipos que no desean una dependencia en el proceso. Necesitan acceso a datos **sin credenciales y sin cambiar su código**, y el **gateway central (G3)** —con su salto de red y su costo— es excesivo para ese caso. Falta el **grado intermedio**.

## Decisión

Adoptar el **sidecar (grado G2)**: un **proceso local** (mismo host o *pod*) al que la aplicación se conecta **sin secretos** (a `localhost`/socket local); el sidecar **custodia la concesión y la credencial** y habla el **protocolo nativo del motor** hacia el servidor.

| Aspecto | Decisión |
| --- | --- |
| Tecnología | **C# · .NET 10 · NativeAOT** (binario pequeño, arranque rápido) |
| Escucha | `localhost` / socket local (la app apunta su DSN ahí) |
| Identidad de carga | **mTLS de vida corta** o **token de Kubernetes**, con rotación automática |
| Motores (G2) | **PostgreSQL** (SCRAM-SHA-256) · **MySQL** (`caching_sha2_password`) · **SQL Server** (TDS 7.4 con TLS en *pre-login* y **TDS 8.0 estricto**) |
| Oracle | **spike** → [ADR-014](ADR-014-estrategia-oracle.md) (no hay proxy TDS/TNS open-source) |
| Identidad de usuario | modo "token por usuario": la app presenta la concesión y el sidecar aplica la identidad con el mecanismo del motor |
| Revocación | cierra conexiones de la empresa/usuario (p95 < 5 s) |
| Licencias | verificación **Ed25519 offline** |
| Empaquetado | binario **NativeAOT firmado** (Linux/Windows), imagen OCI, Helm, **systemd** y **servicio de Windows** |

## Consecuencias

**Positivas:** la app **no cambia de código** (solo apunta el DSN a localhost); **agnóstico de lenguaje**; latencia baja (localhost, p95 < 3 ms); sin secretos en la app; despliegue flexible (VM/K8s/Windows).

**Negativas / costos:** **un proceso por instancia** de app (operación); hay que **implementar y *fuzzear* los *parsers* de protocolo** por motor (superficie de seguridad — mitigado con ≥24 h de *fuzzing*, AC-G2-06); SQL Server exige cuidar TDS 7.4/8.0; Oracle queda sujeto al spike.

## Alternativas consideradas

| Alternativa | Por qué no (como único medio) |
| --- | --- |
| Solo SDK (G1) | Exige cambiar/compilar la app y un SDK por lenguaje; no sirve para apps heredadas |
| Solo gateway (G3) | Salto de red, componente central más pesado y caro; excesivo para una sola app |
| Secretless brokers de terceros (p. ej. CyberArk Secretless) | Válidos como referencia, pero no cubren el catálogo multiempresa, licencias ni la identidad por usuario final de GO |

## Cumplimiento

Satisface `GO-15` (sin credenciales en artefacto), `GO-08/09` (identidad desde la concesión, propagada) y los criterios **AC-G2-01…AC-G2-10**. El sidecar implementa los puertos `ProveedorCredencial`, `PropagadorIdentidad` y `RegistroConcesion` de [D1](../diseno/D1-arquitectura-c4.md).

---
*ADR-004 (propuesta). El sidecar es el grado intermedio: acceso sin secretos y sin tocar el código, agnóstico de lenguaje. Asistido por IA (A2); lo deciden ARQ y Plano de datos (rol ≠ autor).*
