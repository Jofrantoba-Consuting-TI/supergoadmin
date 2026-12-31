# Ingeniería de diseño D1–D4 — SGA2 (broker GO v2)

| Campo | Valor |
| --- | --- |
| Entregable | Las **cuatro disciplinas de diseño co-iguales** del producto nuevo y cómo se enganchan, con la **regla de cierre cruzado** |
| Gate | **G2 (arquitectura)** — revisión ARQ + SEG cierra parte de **C-3** |
| Base | GO-SPEC v0.1 · STRIDE v0.1 · [ADR-015](../adr/ADR-015-go-crypto-perfil-simetrico.md) · TO-BE §6–§7 |
| Nivel de IA | A2 (D1/D2/D3) · **A1 (D4 UX/IxD)** · certifica el humano (rol ≠ autor) |

> **Idea rectora.** El **modelo de datos** son los *sustantivos* (empresa, usuario, concesión, descriptor); el **flujo del broker** son los *verbos* (autenticar → conceder → resolver → prestar conexión → auditar); la **UX de la consola** es cómo el humano gobierna esos verbos. Las tres —más los **contratos** que las unen— se diseñan **a la par**. La **regla de cierre cruzado** es innegociable: un **estado del modelo sin pantalla**, o una **pantalla sin dato/contrato**, es **brecha de diseño**.

## 1. Las cuatro disciplinas

```mermaid
flowchart TB
    FLOW["FLUJO DEL BROKER<br/>autenticar → conceder → resolver → prestar → auditar"]
    D1["D1 · Arquitectura (C4/ADR)<br/>MPC-Limpio · puertos y casos de uso"]
    D2["D2 · Modelo de datos<br/>catálogo + registro Valkey + llaves"]
    D3["D3 · Contratos<br/>GO-SPEC · puertos · API admin (OpenAPI)"]
    D4["D4 · UX consola<br/>empresas · usuarios · sesiones · auditoría"]
    D1 --> FLOW
    D2 --> FLOW
    D3 --> FLOW
    D4 --> FLOW
    D2 <-->|"estados ↔ pantallas"| D4
    D2 -->|"sustantivos a exponer"| D3
    D3 -->|"contratos a representar"| D4
    D1 -->|"fronteras que versiona"| D3
```

| Disc. | Produce | Accountable | Gate | Tope IA | Documento |
| :--: | --- | --- | :--: | :--: | --- |
| **D1** Arquitectura | C4 (contexto/contenedor) · ADR · **MPC-Limpio** (puertos + casos de uso) | Arquitecto / LT | G2→G3 | A2 | [`D1-arquitectura-c4.md`](D1-arquitectura-c4.md) |
| **D2** Modelo de datos | ER del catálogo · objetos del registro Valkey · jerarquía de llaves · migraciones | LT + Esp. datos | G2→G3 | A2 | [`D2-modelo-datos.md`](D2-modelo-datos.md) |
| **D3** Contratos | **GO-SPEC** · interfaces de puertos (Java/.NET) · **API admin OpenAPI** · token exchange | LT producto | G2→G3 | A2 | [`D3-contratos.md`](D3-contratos.md) |
| **D4** UX/IxD | flujos de consola · wireframes · estados/errores · design system JONA | Diseñador UX + PO | G1/G2→G3 | **A1** | [`D4-ux-consola.md`](D4-ux-consola.md) |

## 2. El flujo rector (ECUS)

El flujo que ordena a las cuatro disciplinas —**login → concesión → resolución de datasource → conexión a BD con identidad propagada → auditoría**— se escribe como **ECUS** (caso de uso de sistema con diagrama de secuencia E2E): `../fase-0/ecus-001-flujo-rector.md`.

**Rotación de credenciales de BD:** [`rotacion-credenciales-bd.md`](rotacion-credenciales-bd.md) — algoritmo por generaciones, secuencias y límites; diagrama editable en [`diagramas/`](diagramas/secuencia-rotacion-credenciales-bd.drawio).

## 3. Regla de cierre cruzado (ejemplos en SGA2)

- **D2 → D3:** el estado `SELLADO` de una empresa (dato) **debe** existir en el contrato de la API admin.
- **D3 → D4:** el `kill switch` (revocación, contrato) **debe** tener su botón y confirmación en la consola.
- **D4 → D2:** el flujo de **desbloqueo m-de-n** (UX del custodio) **descubre** que el modelo necesita el estado `SELLADO` y el registro de custodios. Es lazo de realimentación, no cascada.
- **D1 transversal:** la frontera **puerto `ProveedorCredencial`** hace posible cambiar OpenBao por otro KMS sin tocar el núcleo, y D3 la versiona.

## 4. Estado (Fase 0)

| Disc. | Declarado | Artefacto v0.1 |
| :--: | :--: | :--: |
| D1 | ✅ | C4 L1/L2 + fronteras |
| D2 | ✅ | ER catálogo + registro Valkey + llaves |
| D3 | ✅ | GO-SPEC + puertos + API admin (esbozo OpenAPI) |
| D4 | ✅ | flujos de consola + wireframes (esbozo) |

---
*Diseño D1–D4 de SGA2. Cuatro disciplinas co-iguales diseñadas a la par con el flujo del broker. Asistido por IA (A2/A1); lo certifican LT y SEG (rol ≠ autor).*
