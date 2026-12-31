# G1 · Banco de rendimiento, carga y resiliencia (línea base G4)

| Campo | Valor |
| --- | --- |
| Acto | Primera **línea base** de rendimiento/carga/resiliencia del plano de control (camino crítico emitir+resolver concesión) |
| Gate | ADAGIO **G4 · Validación** (*«¿cumple?»*) — este es el **primer slice**, no la validación G4 completa |
| Alcance | `go-control-plane` (núcleo CPU-bound) + `go-adapters` (Valkey real) |
| Fecha | 2026-12-12 · commit local |
| Entorno | Máquina de desarrollo (no banco de CI dedicado); Java 21; Valkey 8.1 en Testcontainers |

> **Honestidad de alcance.** Esto **no** es todavía la validación G4 (que exige perfil de carga acordado, banco dedicado, duración de *soak*, y criterios firmados). Es la **primera medición reproducible** del camino crítico, con tripwires conservadores de regresión y con los números impresos como evidencia. Lo que **no** cubre: *soak*/endurance (horas), caos real (matar contenedores a media operación), multi-tenant a gran escala, ni pooling bajo saturación.

## 1. Qué se midió

| Prueba | Módulo | Mide | Docker |
| --- | --- | --- | :--: |
| `RendimientoNucleoTest` | go-control-plane | throughput + p50/p95/p99 de **emitir+resolver** (AES-256-GCM + HMAC índice ciego + mapa), 1 hilo y concurrente | no |
| `ResilienciaFailClosedTest` | go-control-plane | **fail-closed**: con registro u OpenBao/lista de revocación caídos, **nunca concede** | no |
| `CargaValkeyTest` | go-adapters | carga concurrente contra **Valkey real** (round-trips de red), sin cruce entre tenants | sí |
| `CaosResilienciaTest` | go-adapters | **caos real**: congela el contenedor Valkey (pause) a media operación → fail-closed + recuperación | sí |
| `CaosDatosResilienciaTest` | go-adapters | **caos real** del plano de datos: congela **OpenBao** y la **BD** a media operación → fail-closed + recuperación | sí |

Método: fase de **calentamiento** (deja compilar el JIT), luego N operaciones midiendo latencia por operación con `System.nanoTime()`; percentiles por ordenación; throughput por tiempo de pared. Las aserciones de throughput son **pisos ultra-conservadores** (tripwire de regresión), no el número objetivo.

## 2. Resultados (medidos 2026-12-12)

| Escenario | Throughput | p50 | p95 | p99 | máx |
| --- | ---: | ---: | ---: | ---: | ---: |
| **Núcleo · 1 hilo** (n=20 000) | **≈ 58 700 op/s** | 0,014 ms | 0,023 ms | 0,066 ms | 3,42 ms |
| **Núcleo · 16 hilos** (n=20 000) | **≈ 50 900 op/s** | 0,108 ms | 0,330 ms | 2,361 ms | 108,8 ms |
| **Valkey real · 8 hilos** (n=3 200) | **≈ 4 000 op/s** | 1,672 ms | 3,780 ms | 6,285 ms | 12,4 ms |

Lectura:
- El **núcleo** (cripto + índice ciego) sostiene decenas de miles de op/s con p99 sub-milisegundo en un hilo; el `máx` alto bajo concurrencia es ruido de GC/scheduling (p99 es la métrica fiable).
- Contra **Valkey real**, el flujo completo rinde ≈ 4 000 op/s con **p95 < 4 ms** incluyendo red — el cuello de botella es el round-trip, como se esperaba. Cada concesión resuelve con **su propio usuario** (sin cruce entre los 8 tenants concurrentes).

## 3. Resiliencia fail-closed (3/3 ✅)

| Caso | Resultado |
| --- | :--: |
| Infra sana → **concede** (control positivo; prueba que el banco observa concesiones) | ✅ |
| **Registro caído** (doble que lanza) → **no concede** | ✅ |
| **Lista de revocación caída** (no se puede confirmar «no revocada») → **no concede** | ✅ |
| **Caos real · Valkey** (`CaosResilienciaTest`): se congela el **contenedor Valkey** (`docker pause`) a media operación → **ni concede ni emite**; al reanudar, **recupera** | ✅ |
| **Caos real · OpenBao** (`CaosDatosResilienciaTest`): se congela **OpenBao** → **no emite credencial dinámica → no abre conexión**; al reanudar, **recupera** | ✅ |
| **Caos real · BD** (`CaosDatosResilienciaTest`): se congela **PostgreSQL** → **no abre conexión** (acotado por `socketTimeout`); al reanudar, **recupera** | ✅ |

Invariante demostrado: *si no se puede comprobar que la concesión es válida y no revocada, o no se puede obtener credencial/conexión, se deniega* — nunca «conceder ante la duda». Y el broker **se recupera** sin intervención cuando la infraestructura vuelve, en las **tres** dependencias del flujo rector (Valkey · OpenBao · BD).

> **Hardening derivado del caos:** se añadió un **tope de petición** (`requestTimeout`) a `ProveedorCredencialOpenBao` — un OpenBao colgado ya no bloquea la emisión indefinidamente, sino que falla cerrado. Lo descubrió esta prueba, no la revisión de código.

## 4. Totales tras el banco

`go-control-plane` **46/46** (+5: `RendimientoNucleoTest` 2, `ResilienciaFailClosedTest` 3) · `go-adapters` **24/24** (+4: `CargaValkeyTest`, `CaosResilienciaTest`, `CaosDatosResilienciaTest` 2) · `go-crypto` 1/1. ArchUnit 4 reglas verde.

## 5. Pendiente para cerrar G4 (no cubierto aquí)

1. **Perfil de carga acordado** y **banco dedicado** (no la máquina de dev) con criterios de aceptación firmados.
2. **Soak/endurance** (horas) para detectar fugas de memoria/descriptores y deriva de latencia.
3. **Caos/resiliencia real**: ✅ hecho para las **tres** dependencias (Valkey · OpenBao · BD); falta medir **tiempos de recuperación bajo carga** y combinar caos con *soak*.
4. **Escala multi-tenant** (miles de empresas/roles) y **saturación del pool** HikariCP.
5. **Rendimiento por motor** (PG/MySQL/SQL Server) del flujo de datos, no solo del plano de control.
6. **Pentest sin críticos/altos** + **suite de conformidad** — el resto del gate G4.

---
*Línea base de rendimiento/carga/resiliencia de G1 (SGA2). Primer slice de G4; reproducible vía `mvn test`. No sustituye la validación G4 completa. Asistido por IA (A3); la certificación G4 es acto humano (`AI-02`), rol ≠ autor (`SOD-01`).*
