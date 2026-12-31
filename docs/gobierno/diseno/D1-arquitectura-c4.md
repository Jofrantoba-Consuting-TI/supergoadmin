# D1 · Arquitectura (C4) — SGA2 broker GO v2

| Campo | Valor |
| --- | --- |
| Entregable | Vistas **C4 L1 (contexto) y L2 (contenedor)** + estilo **MPC-Limpio** ([ADR-001](../adr/ADR-001-estilo-arquitectonico-mpc-limpio.md)) |
| Gate | G2 (define) → G3 (gobierna) · Nivel IA A2 |
| Base | GO-SPEC v0.1 · TO-BE §3, §6; **ADR-001** + ADR-004/013/014/015/016/018/019 |

## 1. C4 · L1 — Contexto

```mermaid
flowchart TB
    subgraph PERS["Personas"]
        UF["Usuario final"]
        AE["Admin de empresa"]
        CU["Custodio"]
    end
    GO["**SGA2 · Broker GO v2**<br/>entrega acceso a datos sin credenciales en el artefacto,<br/>con identidad propagada y auditoría por usuario"]
    APPS["Aplicaciones del cliente<br/>(Java / .NET / cualquiera vía sidecar)"]
    subgraph EXT["Sistemas externos"]
        DB[("BD por empresa<br/>PostgreSQL · MySQL · SQL Server · Oracle · motor propio")]
        IDP["IdP OIDC (federación)"]
        KMS["KMS / HSM"]
        SIEM["SIEM"]
    end
    UF --> APPS --> GO
    AE --> GO
    CU --> GO
    GO --> DB
    GO --> IDP
    GO --> KMS
    GO --> SIEM
```

## 2. C4 · L2 — Contenedores

```mermaid
flowchart TB
    subgraph CP["Plano de control (confianza alta)"]
        CPAPI["cp-api (Java · JONAxMPC)<br/>identidad · catálogo · concesiones · custodia"]
        SPA["Consola SPA (JONA)"]
        CBFF["consola-bff<br/>token-handler de la consola"]
    end
    subgraph DP["Plano de datos (por grado)"]
        SDK["G1 · SDK (Java/.NET)"]
        SIDE["G2 · Sidecar (C#)"]
        GW["G3 · Gateway (C#)"]
    end
    subgraph PLAT["Plataforma"]
        REG[("Valkey · registro")]
        VA["OpenBao · credenciales dinámicas + Transit"]
        CAT[("PostgreSQL · catálogo del plano de control")]
        OBS["Observabilidad OTel / SIEM<br/>OTLP → colector (ADR-019)"]
    end
    DB[("BD por empresa")]
    SPA --> CBFF --> CPAPI
    CPAPI --> CAT
    CPAPI --> VA
    CPAPI -->|"escribe concesión/eventos"| REG
    SDK & SIDE & GW -->|"resuelve concesión"| REG
    SDK & SIDE & GW -->|"credencial dinámica"| VA
    SDK & SIDE & GW -->|"conexión + identidad propagada"| DB
    CP & DP --> OBS
```

> **Nota.** La **consola** (plano humano) usa su propio **`consola-bff` token-handler** (patrón idéntico al de CADENZA: sin tokens en el navegador). El **plano de datos** (SDK/sidecar/gateway) **no** pasa por BFF: porta el **token de concesión** directo al registro.

## 3. Estilo: **MPC-Limpio** ([ADR-001](../adr/ADR-001-estilo-arquitectonico-mpc-limpio.md))

Tres anillos nombrados en **MPC** (vocabulario y *codegen* de la casa), con la **costura de puertos de Hexagonal** y la **regla de dependencia de Clean**. Toma lo mejor de cada uno: puertos/adaptadores intercambiables (Hexagonal), regla de dependencia estricta + casos de uso explícitos (Clean), consistencia JONAxMPC (MPC).

| Anillo | Rol | En SGA2 |
| --- | --- | --- |
| **Model** (dominio puro) | *Entities* (Clean) | Empresa+estado, Concesión, Descriptor (sin secreto), Política — sin JPA ni motor |
| **Process** (casos de uso) | *Interactors* (Clean) · **define los puertos** | EmitirConcesión · ResolverDatasource · PropagarIdentidad · Revocar · PublicarAuditoría |
| **Control-In** (driving) | *adapters* de entrada | cp-api · consola-bff · entrypoint SDK · *listeners* sidecar/gateway |
| **Control-Out** (driven) | *adapters* que **implementan** puertos | motores · OpenBao · Valkey · SIEM · persistencia del catálogo |

**Puertos (los define Process; los implementa Control-Out):**

| Puerto | Qué abstrae | Adaptadores (Control-Out) |
| --- | --- | --- |
| `RegistroConcesion` | emitir/resolver/revocar concesiones | Valkey (RESP) · (etcd alterno) |
| `RepositorioDescriptor` | descriptor de conexión por (empresa, rol) | catálogo + Valkey cache |
| `ProveedorCredencial` | credencial de BD dinámica / referencia | OpenBao · KMS |
| `PropagadorIdentidad` | identidad del usuario sobre la conexión | SQL Server · PostgreSQL · Oracle · MySQL |
| `FuenteDatosMultiTenant` | pool por (empresa, rol, versión) | HikariCP (Java) · `DbDataSource` (.NET) |
| `PublicadorAuditoria` | evento encadenado → SIEM | syslog · OTLP |

**Leyes (innegociables, de [ADR-001](../adr/ADR-001-estilo-arquitectonico-mpc-limpio.md)):**
- **Regla de dependencia (Clean):** el código apunta **solo hacia adentro** — `Control → Process → Model`; el dominio no depende de ningún adaptador.
- **Puertos (Hexagonal):** Control-Out **implementa** lo que Process **define** (inversión de dependencia); los adaptadores de motor **no dependen entre sí**.
- **El contrato no filtra el dominio (`ARQ-03`):** cruza la frontera el **DTO/contrato**, no la `@Entity`.
- **Frontera de confianza única (análogo `SEC-04`):** el **decisor de acceso** vive en **Process/Model**, nunca en un adaptador; **la credencial/descriptor con secreto no sale de Process**.
- Verificable con **ArchUnit / NetArchTest** (falla si una dependencia apunta hacia afuera o si una `@Entity` cruza el contrato).

## 4. Despliegue (grados) y transversalidad

- **G1** corre embebido en la app; **G2** como proceso local (NativeAOT); **G3** como servicio HA (≥2 réplicas, balanceo L4). El **plano de control es común** a los tres.
- **Nodos sin estado** (el estado vive en Valkey) → escala horizontal; **fail-closed** ante pérdida de dependencias (`GO-18`).

## 5. Decisiones de arquitectura (ADR)

| ADR | Decisión | Estado |
| --- | --- | :--: |
| ADR-001 | Estilo **MPC-Limpio** (MPC + Hexagonal + Clean) | Propuesta ✅ |
| ADR-015 | Perfil cripto **GO-SYM-1** (`go-crypto` Java/.NET) | Propuesta ✅ |
| ADR-013 | Registro distribuido en **Valkey**; modelo de concesiones | ⏳ |
| ADR-004 | **Sidecar** (G2): plano de datos local sin secretos | ⏳ |
| ADR-014 | Estrategia **Oracle**: núcleo cerrado y probado (identidad `SYS_CONTEXT`/client identifier, credenciales dinámicas, DRCP); **proxy TNS deferido**; cierre formal pendiente (H11). Ver `cierre-oracle.md` | ⏳ Propuesta |
| ADR-016 | **OpenBao** como gestor de secretos (credenciales dinámicas, lease+TTL) | ⏳ Propuesta (SPK-02 ✅) |
| ADR-018 | Estrategia de **pooling por grado** (DRCP / por transacción) | ✅ Aceptada |
| ADR-019 | **Observabilidad OpenTelemetry** (logs/métricas/trazas, no-fuga de secretos) | ⏳ Propuesta |
| ADR-020 | **GO Observador**: CDC propio con Kafka y Flink ([detalle](../adr/ADR-020-go-observador-cdc.md)) | ⏳ Propuesta (lab PostgreSQL ✅) |

---
*D1 · Arquitectura C4 de SGA2. Estilo **MPC-Limpio** (ADR-001): anillos MPC + puertos de Hexagonal + regla de dependencia y casos de uso de Clean; plano de control común, plano de datos por grado. Asistido por IA (A2); lo certifica ARQ (rol ≠ autor).*
