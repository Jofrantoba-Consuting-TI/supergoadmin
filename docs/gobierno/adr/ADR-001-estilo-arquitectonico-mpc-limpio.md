# ADR-001 · Estilo arquitectónico — **MPC-Limpio** (núcleo limpio + puertos, en vocabulario MPC)

| Campo | Valor |
| --- | --- |
| Estado | **Propuesta** (fundacional · Fase 0 · G2) — pendiente de revisión ARQ + SEG (C-3) |
| Fecha | 2026-12-12 |
| Decisores | Arquitectura + Seguridad |
| Nivel de IA | A2 (IA redacta; humano decide y certifica) |
| Relacionado | [D1](../diseno/D1-arquitectura-c4.md) · GO-SPEC v0.1 · arquetipo de casa `mpcxjona-archetype` (`ARQ-03`) |

## Contexto

SGA2 es un **broker de credenciales de riesgo crítico**: un adaptador mal acoplado o un decisor de acceso ubicado en el borde serían una brecha. Hacían falta tres cosas a la vez, que **ningún estilo da solo**:

- **swappability** real por motor/infra y **testabilidad** con dobles → **Hexagonal** (puertos y adaptadores);
- una **regla de dependencia estricta** y una **capa de casos de uso explícita** e independiente de *frameworks* → **Clean Architecture**;
- **coherencia con la casa**: vocabulario, *codegen* (`mpcxjona-archetype`), par frontend **JONA** y la regla "la `@Entity` no cruza el contrato" (`ARQ-03`) → **MPC** (Model·Process·Control).

## Decisión

Adoptar **MPC-Limpio**: tres anillos concéntricos **nombrados en MPC**, con la **costura de puertos de Hexagonal** y la **regla de dependencia de Clean**, **alineado con el patrón de la casa [JONAxMPC](#correspondencia-con-jonaxmpc-patrón-de-la-casa)** (Controller·Process·Service·Repository·Entity).

```mermaid
flowchart LR
    subgraph CIN["Control-In (driving)"]
      A["cp-api · consola-bff · SDK · listeners sidecar/gateway"]
    end
    subgraph PROC["Process (casos de uso)"]
      B["EmitirConcesion · ResolverDatasource · PropagarIdentidad · Revocar · PublicarAuditoria<br/>**define los puertos**"]
    end
    subgraph MOD["Model (dominio puro)"]
      C["Empresa+estado · Concesion · Descriptor(sin secreto) · Politica"]
    end
    subgraph COUT["Control-Out (driven)"]
      D["adaptadores motor · OpenBao · Valkey · SIEM · persistencia catalogo"]
    end
    A -->|invoca| B
    B -->|depende| C
    D -.->|implementa puertos| B
```

| Anillo (MPC) | Rol (Clean) | Mecanismo (Hexagonal) | En SGA2 |
| --- | --- | --- | --- |
| **Model** | Entities (reglas de empresa) | — (centro) | dominio **puro**: Empresa+estado, Concesión, Descriptor (sin secreto), Política |
| **Process** | **Use Cases / Interactors** | **define los puertos** | EmitirConcesión · ResolverDatasource · PropagarIdentidad · Revocar · PublicarAuditoría |
| **Control-In** | Interface Adapters (driving) | *adapters* de entrada | cp-api · consola-bff · entrypoint SDK · *listeners* sidecar/gateway |
| **Control-Out** | Interface Adapters (driven) | *adapters* que **implementan** puertos | motores (PG/MySQL/SQLServer/Oracle) · OpenBao · Valkey · SIEM · persistencia del catálogo |

### Leyes (innegociables)

1. **Regla de dependencia (Clean):** el código fuente apunta **solo hacia adentro** — `Control → Process → Model`. Nunca al revés.
2. **Puertos (Hexagonal):** los **define Process**; **Control-Out los implementa** (inversión de dependencia). Control-In **invoca** casos de uso.
3. **Casos de uso explícitos (Clean):** cada flujo del broker es un *interactor* nombrado — es lo que narra la **banda Process de la ECUS**.
4. **El contrato no filtra el dominio (`ARQ-03`/MPC):** lo que cruza la frontera es **DTO/contrato**, no la `@Entity` ni la entidad de dominio.
5. **Frontera de confianza única (análogo `SEC-04`):** el **decisor de acceso** (empresa·rol·estado) vive en **Process/Model**, jamás en un adaptador; **la credencial y el descriptor con secreto no cruzan hacia afuera de Process**.

> **Refinamiento sobre el MPC base:** en el arquetipo de casa la **persistencia JPA** suele vivir en *Model*. Por ser broker crítico, aquí el **Model es dominio puro** y la **persistencia es un adaptador Control-Out** — así el dominio no depende de JPA ni del motor. Es un refinamiento, no una ruptura: el vocabulario MPC y el *codegen* se mantienen.

### Correspondencia con JONAxMPC (patrón de la casa)

MPC-Limpio **es** [JONAxMPC](https://jofrantoba) aplicado a un broker hexagonal: las cinco capas de la casa se mapean a los anillos, y se adoptan su **regla de dependencia** y su **convención de nombres** como normativas.

| Capa JONAxMPC | Anillo MPC-Limpio | En el broker GO |
| --- | --- | --- |
| **Controller** (`@RestController`) | Control-In | `cp-api` (REST) · `consola-bff` · entrypoint SDK · *listeners* — módulos de **borde**; al SDK lo invoca el Controller/Repository de la app cliente |
| **Process** (`@Component`, casos de uso) | **Process** | `go-control-plane/proceso`: `ProcesoConcesion` · `ProcesoDatasource` · `ProcesoAuditoria` — **definen los puertos** |
| **Service** (lógica de dominio, Entity→DTO) | Process/Model | reglas de dominio del broker (hoy delgadas; viven junto a Process/Model) |
| **Repository** (`@Repository`) | Control-Out | adaptadores *driven* que **implementan** los puertos: `RegistroConcesion*`, `RepositorioDescriptor`, `ProveedorCredencial*`, `FuenteDatos*`, `PropagadorIdentidad*`, `PublicadorAuditoria*` (Valkey, OpenBao, JDBC…) |
| **Entity** (`@Entity`) / **DTO** | Model / contrato | dominio puro + DTOs de `go-contracts` (Concesión, Descriptor, …); aquí la persistencia JPA **no** vive en Model (ver refinamiento) |

**Convención de nombres (normativa):** la capa de casos de uso se nombra **`Proceso*`** (por el verbo/dominio del caso de uso), **no `Servicio*`** — en JONAxMPC `Servicio`/`@Service` es la capa de **lógica de dominio por entidad**, distinta de Process. Puertos y DTOs conservan los nombres de [D3](../diseno/D3-contratos.md).

**Diferencias legítimas del broker** (GO es una **librería/SDK hexagonal**, no una app web CRUD):
1. el **Controller** vive en módulos de borde, no en el núcleo;
2. los adaptadores *driven* (Valkey/OpenBao/JDBC) cumplen el rol **Repository** a través de **puertos explícitos** (la costura hexagonal que JONAxMPC deja implícita en la interfaz `Repository`);
3. el acceso a BD (`java.sql`) ocurre **solo** en la capa Repository/Control-Out, **nunca** en Process — verificado por ArchUnit.

## Consecuencias

**Positivas:** coherencia con la casa (JONAxMPC, JONA, codegen); **testabilidad** (puertos con dobles, núcleo sin infra); **seguridad** (decisor central, secreto que no sale de Process); **motores intercambiables** sin tocar el núcleo; casos de uso que mapean 1:1 con la ECUS y con las APIs.

**Negativas / costos:** más ceremonia que un MPC plano (interfaces de puerto + DTOs de frontera); exige **disciplina** para no filtrar `@Entity` ni dominio; curva para equipos habituados a "MPC con JPA en Model". Se mitiga con el *codegen* y con el *quality gate* (`RNF-11`).

## Alternativas consideradas

| Alternativa | Por qué no |
| --- | --- |
| **MPC plano** (casa, por defecto) | Simple, pero sin puertos explícitos ni regla de dependencia estricta → riesgo inaceptable para un broker de credenciales |
| **Hexagonal puro** | Da puertos, pero pierde el vocabulario/codegen de la casa y deja los casos de uso implícitos |
| **Clean puro** | Da rings y casos de uso, pero más ceremonia y sin alinear con MPC/JONA |

**Elegido el híbrido**: lo mejor de los tres, con el costo de disciplina.

## Cumplimiento

Es la base de [D1](../diseno/D1-arquitectura-c4.md) (§3) y de la **banda Process** de la ECUS-GO-001. Verificación: pruebas de arquitectura (ArchUnit / NetArchTest) que fallan si una dependencia apunta hacia afuera o si una `@Entity` cruza el contrato.

---
*ADR-001 (propuesta, fundacional). MPC-Limpio = anillos MPC + costura de puertos (Hexagonal) + regla de dependencia y casos de uso (Clean). Asistido por IA (A2); lo deciden ARQ y SEG (rol ≠ autor).*
