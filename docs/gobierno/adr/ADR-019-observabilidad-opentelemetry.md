# ADR-019 · Observabilidad con **OpenTelemetry** (logs, métricas, trazas)

| Campo | Valor |
| --- | --- |
| Estado | **Propuesta** (Fase 0 · G2) |
| Fecha | 2026-12-14 |
| Decisores | Arquitectura + Seguridad + SRE/Operaciones |
| Nivel de IA | A2 (IA redacta; humano decide y certifica) |
| Relacionado | `RNF-10` (plataforma-ingenieria §6) · auditoría `ProcesoAuditoria`/`PublicadorAuditoria` (GO-07) · [ADR-016 OpenBao](ADR-016-gestor-secretos-openbao.md) · [ADR-013 Valkey](ADR-013-registro-valkey-concesiones.md) (misma lógica de licencia/BYOC) · transporte dual-mode (GO-19) |

## Contexto

`RNF-10` ya pide **OpenTelemetry** (trazas/métricas/logs correlacionados por `trace_id`), pero no hay
diseño ni implementación. GO es un **broker de seguridad**: maneja credenciales dinámicas, tokens
opacos, identidad por usuario final y llaves. Eso impone dos restricciones que un diseño de
observabilidad genérico no contempla:

1. **Los logs/telemetría NO pueden contener secretos.** GO existe para **sacar** los secretos del
   artefacto, del texto plano y de los clientes (corrige H-03, H-06). Un `log` descuidado con la
   credencial dinámica, el token, la URL con password o una llave recrea justo el hallazgo que GO
   repara. El riesgo es **estructural**, no de estilo.
2. **Ya existe una cadena de auditoría** (`ProcesoAuditoria`: eventos encadenados con HMAC-SHA-256,
   atribuidos al usuario final, *tamper-evident*). La auditoría y los logs operacionales son
   **concerns distintos** y no deben fundirse.

Además, SGA2 se entrega **SaaS *y* BYOC**: el stack de observabilidad debe ser **portable y sin
*lock-in*** (mismo criterio que llevó a OpenBao y Valkey).

## Decisión

Adoptar **OpenTelemetry (OTLP)** como estándar único para las **tres señales** —logs, métricas y
trazas— correlacionadas por `trace_id`, con las siguientes decisiones:

### D1 · Auditoría ≠ logs: dos tuberías separadas, correlacionadas

| | **Auditoría** (`ProcesoAuditoria`) | **Logs/telemetría operacional** (OTel) |
| --- | --- | --- |
| Propósito | *quién hizo qué* — cumplimiento, **no-repudio**, DAM | *cómo se comportó* — debugging, SRE |
| Integridad | *tamper-evident* (HMAC encadenado) | best-effort, muestreada |
| Destino | **SIEM / WORM**, retención larga, acceso restringido | backends OTLP, retención corta |
| Clave | `usuario_final` (PII, necesaria) | `trace_id` + id de evento |

OTel **no** es *tamper-evident* → **no** sustituye al trail de auditoría. La auditoría **no** viaja por
el canal de logs OTLP. Se **correlacionan** incluyendo el `trace_id` en el evento de auditoría y el id
de evento en el log.

### D2 · Regla no-secretos, enforzada estructuralmente

- **Prohibido** en cualquier señal: credencial dinámica, token opaco, llave (privada/HMAC/KEK),
  connection string con password, cuerpo de secreto. `usuario_final` → ver D4.
- **Enforcement** (no disciplina): (a) tipos de secreto que **no serializan** y se limpian
  (`CredencialEfimera.limpiar()` ya existe; se extiende a un `toString`/serializer que nunca expone);
  (b) **allow-list** de atributos `go.*` (lo no listado no se emite); (c) **procesador de redacción**
  en el Collector como **segunda línea** (defensa en profundidad). En **G1 (SDK)** la redacción vive
  **en GO**, no se delega al logging de la app anfitriona.

### D3 · Convención semántica `go.*`

- **Resource**: `service.name` (`go-control-plane` | `go-adapters` | `go-sidecar` | `go-gateway`),
  `service.version`, `deployment.environment`, **`go.grado`** (`G1`|`G2`|`G3`), id de nodo.
- **Atributos de evento**: `go.empresa` (tenant), `go.rol`, `go.operacion`
  (`resolver_concesion`|`emitir_credencial`|`abrir_pool`|`propagar_identidad`|`revocar`|`cupo`),
  `go.resultado` (`ok`|`fail_closed`|`denegado`), `go.motor`, `db.system`, latencia.
- **Métricas** (Micrometer→OTLP): concesiones/s, emisiones de credencial, **tasa de `fail_closed`**,
  saturación de pool, uso de **cupo**, latencias p95/p99 (hay línea base en [rendimiento-g4](../g1/rendimiento-g4.md)).

### D4 · PII y `usuario_final`

`usuario_final` es **PII** y la **clave de atribución** → su hogar es la **auditoría** (lo exige el
no-repudio). En **logs operacionales**: por defecto **no** se emite; si se requiere correlación, un
**seudónimo** (HMAC con sal **por tenant**), nunca el valor en claro. En **métricas**: **jamás**
(PII + cardinalidad). Decisión revisable con DPO/legal.

### D5 · Multi-tenant y cardinalidad

`go.empresa` es atributo de primera clase (dashboards/alertas por tenant), pero el backend **aísla por
tenant** (un tenant no ve la telemetría de otro). Atributos de **alta cardinalidad** (usuario,
id de concesión, token-hash) **no** van en métricas; en trazas/logs solo si aportan y pasan la
allow-list.

### D6 · Topología: Collector como frontera, OTLP sobre TLS

GO exporta **OTLP** a un **OpenTelemetry Collector** que actúa de **frontera de confianza**: aplica
redacción/filtrado, enruta a backends (logs, trazas, métricas **cada una a lo suyo**) y mantiene la
**auditoría aparte** (→ SIEM/WORM). El transporte GO→Collector y Collector→backend usa **TLS 1.3**,
reutilizando la disciplina **dual-mode** del transporte (GO-19): seguro por defecto, apagable por
componente donde la infra del adoptante aún no lo soporte. **Backends neutrales** (cualquiera que
hable OTLP: p.ej. Grafana/Tempo/Loki/Prometheus, o el del cliente en BYOC) — **sin *lock-in***.

### D7 · Por grado

- **G1 · SDK**: instrumentación **en proceso** dentro del JVM de la app; redacción en GO; OTLP al Collector.
- **G2 · Sidecar** / **G3 · Gateway**: GO es dueño del proceso → control total del pipeline.

```mermaid
flowchart LR
  subgraph GO["GO (G1/G2/G3)"]
    APP["Flujo rector<br/>resolver · emitir · abrir pool · propagar · revocar"]
    RED["Redacción + allow-list go.*<br/>(secretos NO salen)"]
    APP --> RED
  end
  COL["OTel Collector<br/>(frontera: redacción 2.ª línea, filtrado, routing)"]
  RED -- "OTLP / TLS 1.3" --> COL
  COL -- logs --> L["Logs (Loki/ES)"]
  COL -- trazas --> T["Trazas (Tempo/Jaeger)"]
  COL -- métricas --> M["Métricas (Prometheus)"]
  AUD["ProcesoAuditoria<br/>HMAC encadenado (tamper-evident)"]
  AUD -- "tubería aparte" --> SIEM[("SIEM / WORM")]
  APP -. "trace_id ↔ id evento (correlación)" .- AUD
```

## Consecuencias

**Positivas:** observabilidad *secure-by-design* (la no-fuga de secretos es estructural, no confiada
al dev); **correlación** de las 3 señales por `trace_id`; **portable** y sin *lock-in* (OTLP) — encaja
con BYOC; separa limpio auditoría (integridad) de ops (volumen); reaprovecha la línea base de
rendimiento G4 y el transporte dual-mode.

**Negativas / costos:** hay que **instrumentar** control-plane y adapters (Java + .NET) y mantener la
**disciplina de convenciones** `go.*`; el **Collector** es un componente nuevo a desplegar, asegurar y
operar (y ve metadatos de tenant → es un objetivo); la decisión de **PII/seudonimización** hay que
sostenerla con DPO/legal; muestreo/retención requieren política.

## Alternativas consideradas

| Opción | Evaluación |
| --- | --- |
| **Logs planos a stdout + ELK sin OTel** | Rechazada: sin correlación trazas↔logs, sin estándar, sin convención de atributos; la no-fuga quedaría a disciplina. |
| **Meter la auditoría dentro de OTel** | Rechazada: OTel **no** es *tamper-evident*; rompería el no-repudio (GO-07). |
| **APM SaaS propietario** (Datadog/New Relic/…) | Rechazada como estándar: *lock-in* y fricción en BYOC. OTLP permite usarlos como *backend* opcional. |
| **OpenTelemetry (OTLP) + Collector** | **Elegida.** Estándar abierto, 3 señales, portable, frontera de redacción. |

## Cumplimiento y seguimiento

Satisface **`RNF-10`**. Se relaciona con **GO-07** (atribución/auditoría — **separada**, no sustituida)
y **GO-19** (TLS del propio *pipeline* de telemetría). **Criterio de cierre:** (1) *slice* de
implementación — fachada de **redacción** + **un evento del flujo rector** emitido con traza/latencia y
su **test** de que ningún secreto aparece; (2) **config del Collector** (OTLP/TLS + procesador de
redacción) en un lab; (3) convención `go.*` documentada en diseño; revisado por ARQ + SEG (rol ≠ autor).

> **Avance (2026-12-30, Java y .NET):** el SDK publica los eventos del flujo rector y hay configuración del
> Collector con TLS 1.3 y redacción, probada de punta a punta
> ([go-observabilidad](../../../modules/go-observabilidad/README.md)). Faltan métricas, trazas y la revisión
> de ARQ/SEG.
>
> **Pendiente:** este ADR pasa a **"Aceptada"** cuando el *slice* y la config del Collector estén
> validados y ARQ/SEG lo refrenden.

---
*ADR-019 (propuesta). Observabilidad OTel con no-fuga de secretos estructural y auditoría separada.
Asistido por IA (A2); lo deciden ARQ/SEG/SRE (rol ≠ autor).*
