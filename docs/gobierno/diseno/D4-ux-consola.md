# D4 · UX / IxD — Consola de SGA2

| Campo | Valor |
| --- | --- |
| Entregable | **Flujos de interacción** + **wireframes (esbozo)** + estados/errores + design system de la consola de gobierno |
| Gate | G1/G2 (define) → G3 (design system + pantallas) · **Nivel IA A1** (la IA asiste; el diseñador/PO decide) |
| Base | GO-SPEC v0.1 · D2 (estados) · D3 (contratos) · TO-BE §9.4 |

> **Por qué A1.** La consola gobierna actos sensibles (desbloqueo m-de-n, *kill switch*, sellado): la decisión de interacción necesita **criterio humano**; la IA propone patrones, no cierra la experiencia.

## 1. Actores y sus tareas

| Actor | Tareas en la consola |
| --- | --- |
| **Custodio** | **desbloqueo m-de-n** (arranque sellado) · alta/baja de empresas · rotación de llaves |
| **Admin de empresa** | usuarios/roles · sesiones activas + **revocación** · auditoría · estado de la empresa |
| **Auditor** | ver cadena de auditoría · **exportar evidencia** (SBS/SIEM) |

## 2. Flujos de interacción (los que descubren datos y contratos)

```mermaid
flowchart LR
    subgraph OPS["Consola (JONA)"]
        UNSEAL["Desbloqueo m-de-n"]
        ONB["Onboarding de empresa"]
        USR["Usuarios y roles"]
        SES["Sesiones + revocación (kill switch)"]
        AUD["Auditoría + exportar evidencia"]
        SEAL["Suspender / Sellar empresa"]
    end
    UNSEAL --> ONB --> USR --> SES
    SES --> AUD
    ONB --> SEAL
```

| Flujo | Pasos clave | Estado/dato (D2) | Contrato (D3) |
| --- | --- | --- | --- |
| **Desbloqueo m-de-n** | custodios aportan *shares* Shamir → se desella el catálogo | `SELLADO→ACTIVO` | custodia (OpenBao) |
| **Onboarding empresa** | datos + motor → provisioning (BD/esquema/identidades) → `ProbarConexion` | `PROVISIONANDO→ACTIVO` | `POST /empresas` |
| **Usuarios y roles** | alta con MFA/passkey; asignar rol de BD y modo de identidad | `USUARIO`,`MEMBRESIA` | `POST /usuarios` |
| **Sesiones + revocación** | ver sesiones activas; **revocar** usuario/empresa (p95 < 5 s) | concesión (Valkey) | `DELETE /concesiones` |
| **Auditoría + evidencia** | ver cadena íntegra; filtrar; **exportar** | `EVENTO_AUDITORIA` | `GET /auditoria` |
| **Suspender/Sellar** | *kill switch* comercial o de seguridad | `SUSPENDIDO`/`SELLADO` | `PATCH /estado` |

## 3. Wireframes (esbozo textual · v0.1)

- **Shell:** barra lateral (Empresas · Usuarios · Sesiones · Auditoría · Custodia), cabecera con empresa/entorno, estados canónicos de error.
- **Desbloqueo m-de-n:** tarjeta con progreso "k de n *shares*"; sin mostrar secretos; bitácora del acto.
- **Detalle de empresa:** chip de **estado** (ACTIVO/SUSPENDIDO/SELLADO con color), motor, cupos, descriptor (sin secreto), botones *Suspender/Sellar* con **confirmación de doble paso**.
- **Sesiones:** tabla (usuario, empresa, rol, inicio, origen) + acción **Revocar** con confirmación y *toast* de resultado.
- **Auditoría:** tabla encadenada con verificación de integridad visible; filtro por periodo/usuario; botón **Exportar** (formato SBS/SIEM).

## 4. Reglas de interacción (seguras por diseño)

- `D4-01` · **Ningún secreto en pantalla** (ni descriptor con credencial): solo `SECRETO_REF` (mitiga I1/I5).
- `D4-02` · Actos sensibles (sellar, revocar masivo, rotar llave) exigen **confirmación de doble paso** y quedan en auditoría (mitiga R2).
- `D4-03` · El estado `SELLADO` **se ve** y **bloquea** acciones de datos en la UI (cierre cruzado con D2/D3).
- `D4-04` · El acto humano sensible (desbloqueo, aceptación) **se diseña, no se improvisa** (es donde el humano decide; A1).

## 5. Design system y pendiente

- **Design system JONA** (reuso), estados/errores canónicos, accesibilidad.
- **Pendiente (G3):** wireframes de alta fidelidad, panel del gateway (conexiones/sentencias/latencias), tokens de diseño.

---
*D4 · UX de la consola de SGA2. Gobierna desbloqueo, onboarding, revocación, auditoría y sellado; secreto nunca en pantalla; actos sensibles con doble confirmación. Asistido por IA (A1); lo decide el diseñador/PO (rol ≠ autor).*
