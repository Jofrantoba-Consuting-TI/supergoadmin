# ADR-014 · Estrategia Oracle (identidad, credenciales y DAM)

| Campo | Valor |
| --- | --- |
| Estado | **Propuesta — decisión final pendiente del spike H11** (EDT 5.5) · Fase 0 · G2 |
| Fecha | 2026-12-12 |
| Decisores | Arquitectura + Plano de datos + DBA · revisión **legal** |
| Nivel de IA | A2 (IA redacta; humano decide y certifica) |
| Relacionado | GO-SPEC v0.1 §6 · [ADR-004](ADR-004-sidecar-plano-datos-local.md) · alcance RF-CP-17, RF-G2-07, RF-G3-10 |

## Contexto

Oracle está en la matriz de cobertura, pero **no tiene un proxy de protocolo (TNS) open-source** equivalente a los de PostgreSQL/MySQL/SQL Server, y su protocolo es propietario: **construir un proxy TNS propio es costoso y legalmente sensible**. Aun así hay que entregar, en Oracle, **identidad propagada por usuario**, **credenciales dinámicas** y **DAM**, en los tres grados. El TO-BE plantea tres caminos (a/b/c) y los deja a **spike (H11)**.

## Decisión (propuesta)

Priorizar la **integración nativa gobernada (opción c)** y reservar el proxy TNS como condicional:

| Grado | Mecanismo Oracle |
| --- | --- |
| **Plano de control / G1 / G3** | **Integración nativa gobernada:** usuarios **proxy** (`GRANT CONNECT THROUGH`), **client identifier** (`DBMS_SESSION.SET_IDENTIFIER`), **credenciales dinámicas** (motor Oracle de OpenBao), **DRCP/CMAN** según el licenciamiento del cliente, **Unified Auditing** exportada al SIEM |
| **G2 · Sidecar** | **Agente de credenciales (opción b):** *wallet* rotado desde el plano de control (evita construir un proxy TNS en el sidecar) |
| **Proxy TNS propio (opción a)** | **Condicional:** solo vía **CR-003** si el spike H11 da "go" técnico **y** la revisión legal lo permite |

Aislamiento/auditoría: **VPD / Real Application Security** + **Unified Auditing**.

## Consecuencias

**Positivas:** aprovecha mecanismos **nativos, soportados y legalmente seguros**; evita construir y mantener un proxy TNS; DAM a partir de Unified Auditing; identidad por usuario real (proxy auth + client id).

**Negativas / costos:** depende del **licenciamiento Oracle** del cliente (DRCP/CMAN); en algunos modos el "sin secretos" es menos puro que con proxy; **la decisión final depende del spike H11** (puede cambiar); mayor trabajo de DBA.

## Alternativas consideradas

| Opción | Evaluación |
| --- | --- |
| **(a) Proxy TNS propio** | Máximo "credential-less" y transparencia para apps heredadas, **pero** altísimo costo de ingeniería y **riesgo legal** (protocolo propietario) → condicional (CR-003) |
| **(b) Agente de credenciales con *wallet*** | Encaja bien en el **sidecar**; *wallet* rotado desde el plano de control |
| **(c) Integración nativa gobernada** | **Elegida como primaria**: proxy auth + client id + OpenBao + DRCP/CMAN + Unified Auditing |

## Cumplimiento y seguimiento

Satisface `GO-09` (identidad propagada) y `RF-CP-17/RF-G3-10`.

**Construido (2026-12-14, parcial):** la **propagación de identidad por client identifier** (opción c) ya está implementada y unit-probada — `PropagadorIdentidadOracle` (`DBMS_SESSION.SET_IDENTIFIER` parametrizado + `CLEAR_IDENTIFIER` al revertir, fail-closed) por los mismos puertos que los otros motores, más la URL `jdbc:oracle:thin` (TCP/TCPS) en el borde. El **E2E contra Oracle 19c real** (`FlujoDatosOracleTest`) corrió **verde el 2026-12-14**: `getConnection` por `jdbc:oracle:thin` + identidad del usuario final propagada y leída con `SYS_CONTEXT('USERENV','CLIENT_IDENTIFIER')` (servicio `ORCLCDB`). Es gated por Docker (la imagen crea la BD al arranque, ~7 min) — avance de **AC-G3-07** (identidad verificada en 19c). **Credenciales dinámicas (GO-15, parcial):** el adaptador `ProveedorCredencialOpenBao` es **agnóstico al motor** (sin cambios) y el **SQL de creación/revocación del usuario dinámico está validado en Oracle 19c** (usuario efímero ≠ admin con rol de solo lectura, identidad propagada, revocación con `DROP USER`), con **config-as-code** en [`labs/openbao-oracle`](../../../labs/openbao-oracle). El **E2E vivo** queda **gated** por el **plugin Oracle externo** (`oracle-database-plugin`): OpenBao/Vault **no lo trae en el core** (requiere Oracle Instant Client y tiene implicaciones de licenciamiento), así que lo registra ops. **DRCP** validado en 19c (`START_POOL` + conexión `(SERVER=POOLED)`). **TLS por wallet** y **Unified Auditing** quedan como **config-as-code de despliegue** (DBA): el borde ya elige `tcps://` y la identidad ya es atribuible por client identifier; faltan el wallet/listener TCPS y el relink `uniaud_on` del servidor ([`labs/oracle-hardening`](../../../labs/oracle-hardening)). **Deferido por decisión:** el proxy TNS (condicional, CR-003). Estado consolidado por pieza en el **dossier de cierre**: `../g1/cierre-oracle.md`. La **estrategia completa** sigue pendiente del spike H11.

**Criterio de cierre:** informe del **spike H11** con recomendación y **revisión legal**, decisión registrada aquí (**AC-G2-09**), verificada en **Oracle 19c** y la versión LTS más reciente (**AC-G3-07**).

> **Pendiente:** este ADR se **actualiza a "Aceptada"** cuando el spike H11 cierre. Hasta entonces, el proxy TNS propio **no** se construye.

---
*ADR-014 (propuesta, pendiente de spike H11). Oracle por integración nativa gobernada (proxy auth + OpenBao + DRCP/CMAN + Unified Auditing); sidecar con agente de wallet; proxy TNS solo condicional. Asistido por IA (A2); lo deciden ARQ/DBA + legal (rol ≠ autor).*
