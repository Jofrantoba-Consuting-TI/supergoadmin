# ADR-018 · Estrategia de pooling de conexiones por grado

| Campo | Valor |
| --- | --- |
| Estado | **Aceptada** (2026-12-12) |
| Contexto gate | G1 · build (ADAGIO G3) — documenta una propiedad del grado antes de certificar |
| Decide | Cómo se dimensiona y comparte el pool de conexiones a BD en G1/G2/G3 |
| Relacionado | [ADR-004 sidecar](ADR-004-sidecar-plano-datos-local.md) · [ADR-013 Valkey](ADR-013-registro-valkey-concesiones.md) · CR-G3-3 · CR-G3-9 (cupos) |

## Contexto

El grado **G1 es un SDK embebido**: el pool de conexiones vive **dentro del proceso de cada microservicio**. En el código, `FuenteDatosMultiTenantHikari` mantiene **un pool HikariCP por `(empresa, rol)`** en un `ConcurrentHashMap` local a esa instancia, respaldado por `FuenteDinamicaDataSource` (credencial dinámica fresca por conexión física).

De ahí dos preguntas que condicionan la operación:

1. **Al escalar réplicas, ¿el pool se comparte o se multiplica?**
2. **¿Se puede cambiar el tamaño en caliente / autoescalar?**

La especificación ya previó un **tope de conexiones a nivel de clúster** —el **cupo** (`go:{e}:cupo`, semáforo en el registro Valkey)— pero **no está implementado** (residual **T5 / CR-G3-9**).

## Decisión

1. **G1 — pool por proceso, aislado por tenant.** Un pool HikariCP por `(empresa, rol)` **dentro de cada instancia**. **No** se fuerza un pool compartido entre instancias en G1: compartir exige un proceso central, y ese proceso central **es** el gateway (G3). Un SDK que coordinara pools entre réplicas sería un gateway disfrazado.

2. **Elasticidad acotada por demanda.** `minimumIdle = 0`: un pool `(empresa, rol)` **ocioso baja a 0** conexiones y **crece bajo demanda** hasta `maximumPoolSize`. Rango `0 ↔ max`, dirigido por tráfico. Los tenants inactivos **no cuestan** conexiones.

3. **Redimensionado en caliente, sí; autoescala del techo, no (en el SDK).** El `maximumPoolSize` es **ajustable en tiempo de ejecución** vía `HikariConfigMXBean` (método `redimensionar(empresa, rol, nuevoMax)`), sin recrear el pool ni cortar conexiones vivas. HikariCP es **de tamaño fijo por diseño**: **no** mueve el techo solo según carga. La autoescala *adaptativa del techo* (según presión de la BD / presupuesto global) **no vive en el SDK**: es responsabilidad de un controlador o del gateway (G3), que tienen visión global.

4. **El tope global es el cupo** (CR-G3-9, implementado; ver abajo). Donde no se active, el presupuesto de conexiones se gobierna por **dimensionamiento operativo**:

   ```
   Σ(réplicas × tenants_activos_por_réplica × maximumPoolSize)  ≤  max_connections(BD) × margen
   ```

5. **La convergencia es por grado, no por parche en G1:**
   - **G2 (sidecar)** → pool **por nodo** (lo comparten las apps co-localizadas).
   - **G3 (gateway central)** → **pool centralizado** e identidad por transacción: la BD ve un número **acotado** de conexiones *independiente* del número de réplicas de las apps.

## Consecuencias

**A favor:** sin coordinación distribuida en G1 (simplicidad y robustez); aislamiento fuerte por tenant; los tenants ociosos no consumen; rotación en caliente intacta (T2); redimensionado en caliente disponible para ops.

**En contra / a gobernar:** las conexiones **se multiplican con las réplicas** (N×M) → hay que **dimensionar** `max` conscientemente y, a escala, **activar el cupo** para no agotar `max_connections`. Es una propiedad **conocida y aceptada** del grado G1, no un defecto latente: la centralización llega con G2/G3.

## Alternativas consideradas

- **Pool compartido entre instancias en G1** — *rechazada*: requiere un proceso/servicio central, que es exactamente el **gateway G3**; meterlo en el SDK rompe el grado.
- **Pool elástico sin techo** — *rechazada*: HikariCP (y la buena práctica) favorecen tamaño fijo; un pool sin tope traslada el riesgo a la BD.
- **Autoescala del techo dentro del SDK** — *diferida*: necesita visión global (presión de BD, presupuesto entre réplicas); encaja en el gateway G3 o en un controlador que lea el cupo.

## Implementación (G1, hoy)

- `FuenteDatosMultiTenantHikari.redimensionar(empresa, rol, nuevoMax)` — cambia el techo en caliente (MXBean), sin cortar conexiones. Probado en `RedimensionarPoolTest`.
- `FuenteDatosMultiTenantHikari.maximoActual(empresa, rol)` — lectura del techo actual (observabilidad/ops).
- `minimumIdle = 0` ya activo → encogimiento a cero por ociosidad.
- **Cupo cluster-wide (CR-G3-9) — implementado; rediseñado el 2026-12-30:** la primera versión contaba conexiones *prestadas* y no protegía `max_connections`: con límite 8 se midieron 30 abiertas al autoescalar. Ahora cada conexión **física** lleva un permiso con vencimiento en `go:{e}:cupo` (`ControlCuposValkey`, scripts Lua idénticos en Java y .NET), los pools se ceden conexiones cuando otro espera, y el cupo se pasa al pool con `OpcionesCupo` (reemplaza al decorador `FuenteDatosConCupo`). Es coordinación por un contador compartido, no un pool compartido: la decisión 1 se mantiene. Reglas, medición y límites: [`paridad-sdk.md`](../g1/paridad-sdk.md). Pruebas en los cuatro motores: `CupoPoolPostgresTest`, `CupoPoolMotoresTest`, `CupoE2E`, `CupoMotoresE2E`.
- **Réplica que deja de responder y límite por servidor (2026-12-31, opcionales):** `reteniendoInciertos()` con `ConciliadorCupos`, y `OpcionesCupo.conLimitePorServidor`. Detalle en [`paridad-sdk.md`](../g1/paridad-sdk.md#réplica-que-deja-de-responder).
- **URL por motor en `FuenteDinamicaDataSource` (CR-G3-3) — implementado:** switch PostgreSQL · MySQL · SQL Server (misma forma que `PlanConexion`).

---
*ADR-018 de SGA2. Fija la estrategia de pooling por grado: G1 pool por proceso con elasticidad acotada y redimensionado en caliente; el tope global (cupo) y la centralización son de grados/residuales superiores. Asistido por IA (A3); decisión de arquitectura.*
