# Registro de decisiones de arquitectura (ADR) — SGA2

Decisiones de arquitectura del producto nuevo (broker GO v2), bajo gate **G2** de ADAGIO. Formato: contexto → decisión → consecuencias → alternativas → estado. Toda ADR se revisa por ARQ y SEG (condición **C-3** del G0) antes de habilitar build.

| ADR | Título | Estado |
| --- | --- | :--: |
| [ADR-001](ADR-001-estilo-arquitectonico-mpc-limpio.md) | Estilo **MPC-Limpio** (MPC + Hexagonal + Clean) — fundacional | **Propuesta** (Fase 0) |
| [ADR-004](ADR-004-sidecar-plano-datos-local.md) | Sidecar (G2): plano de datos local sin secretos | **Propuesta** (Fase 0) |
| [ADR-013](ADR-013-registro-valkey-concesiones.md) | Registro distribuido (**Valkey**) y modelo de concesiones | **Propuesta** (Fase 0) |
| [ADR-014](ADR-014-estrategia-oracle.md) | Estrategia **Oracle** (nativo gobernado · agente · proxy TNS) | **Propuesta** — pend. spike H11 |
| [ADR-015](ADR-015-go-crypto-perfil-simetrico.md) | `go-crypto` — perfil criptográfico simétrico **GO-SYM-1** | **Propuesta** (Fase 0) |
| [ADR-016](ADR-016-gestor-secretos-openbao.md) | Gestor de secretos: **OpenBao** (sobre HashiCorp Vault) | **Propuesta** — validado SPK-02 |
| [ADR-017](ADR-017-cripto-agilidad-pqc.md) | **Cripto-agilidad + PQC** (ML-KEM/ML-DSA, híbrido) | **Propuesta** — PoC validado |
| [ADR-018](ADR-018-estrategia-de-pooling-por-grado.md) | **Estrategia de pooling por grado** (G1 pool por proceso · redimensionado en caliente · cupo/gateway como tope global) | **Aceptada** (2026-12-12) |
| [ADR-019](ADR-019-observabilidad-opentelemetry.md) | **Observabilidad OpenTelemetry** (logs/métricas/trazas; no-fuga de secretos estructural; auditoría separada) | **Propuesta** (2026-12-14) |
| [ADR-020](ADR-020-go-observador-cdc.md) | **GO Observador**: CDC propio con Kafka y Flink, conciliado con GO | **Propuesta** (2026-12-28) — lab validado solo en PostgreSQL |
| [ADR-021](ADR-021-gobierno-de-accesos.md) | **Gobierno de accesos**: identidad de la aplicación, concesión aprobada y política guardada | **Propuesta** (2026-12-31) — construida en Java y .NET |

> Numeración heredada del alcance (`../../gestión del proyecto/03-alcance.md` §2.3 F0). Las ADR 001–003, 005–012 se reservan para decisiones previas/transversales si aplican.
