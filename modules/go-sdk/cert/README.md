# Certificación de alta transaccionalidad — Método GO

Arnés que **mete PostgreSQL al límite** (CPU, memoria, disco) y **provoca deadlocks y cortes de
red**, y **certifica** que bajo cada condición adversa el SDK GO mantiene sus invariantes.

/ Harness that drives PostgreSQL to resource exhaustion and faults, certifying the GO SDK's
invariants under each adverse condition.

---

## 1. Criterios de certificación (invariantes NO negociables)

Bajo **cualquier** condición adversa se exige:

1. **Cero fuga de identidad.** La conexión prestada siempre lleva la identidad del usuario final
   actual (`current_setting('go.usuario_final')` == usuario), aunque las conexiones físicas se
   reutilicen entre tenants bajo contención (GO-01, GO-10).
2. **El pool no se corrompe ni se cuelga.** Degrada: los workers hacen cola; nadie recibe una
   conexión con identidad obsoleta.
3. **Fail-closed + reintento de transitorios.** Errores transitorios (deadlock `40P01`,
   serialización `40001`, timeout `57014`, conexión `08xxx`, recursos `53xxx`) se reintentan con
   backoff+jitter; el resto falla de inmediato (GO-18).
4. **Recuperación.** Al retirar la presión / restaurar la red, el sistema vuelve a 0 errores sin
   reiniciar nada (auto-sanación del pool).

Además se mide **degradación con gracia**: el throughput puede caer y la latencia subir, pero los
cuatro invariantes se sostienen.

---

## 2. Acta de certificación — 6/6 PASAN

| Dimensión | Cómo se fuerza el límite | Throughput | vs baseline | p95 | errores | fuga id. |
|---|---|---:|---:|---:|:--:|:--:|
| **baseline** | sin límites | 150 tx/s | — | 559 ms | 0 | **0** |
| **CPU** | cgroup `NanoCPUs` = 0.5 vCPU | 24 tx/s | **16 %** | 3922 ms | 0 | **0** |
| **memoria** | cgroup `Memory` = 640 MiB · `shared_buffers` 32 MB | 145 tx/s | 97 % | 618 ms | 0 | **0** |
| **disco** | RAM 768 MiB + working set ~1 GiB ≫ caché (lee disco) | 130 tx/s | 86 % | 499 ms | 0 | **0** |
| **red** | Toxiproxy: latencia 150 ms · corte total · recuperación | — | — | 2245 ms¹ | ²  | **0** |
| **deadlock** | 8 filas, pares en orden inconsistente (inversión) | — | — | — | ³ | **0** |

**Escenarios extra** (`dotnet run -c Release -- extra`):

| Dimensión | Qué estresa | Resultado | errores | fuga id. |
|---|---|---|:--:|:--:|
| **carga-8MiB** | payload 8 MiB/tx (escribe 8 + lee 8) | 26 tx/s · **417 MiB/s** · p95 1191 ms | 0 | **0** |
| **saturacion-128w** | 128 workers sobre pool de 16 (contención) | 254 tx/s · p95 185 ms · p99 286 ms (hace cola, no se cuelga) | 0 | **0** |
| **soak-90s** | carga sostenida 2×45 s | **corrección estable** (0 err / 0 fuga sostenidos); el throughput cae (A≈95→B≈47 tx/s) por *bloat* MVCC/TOAST de 1 MiB `synchronous_commit` — **hallazgo de tuning de BD** (autovacuum/fillfactor), no del stack GO | 0 | **0** |

- ¹ p95 bajo 150 ms de latencia inyectada por salto; en el **corte** se rechazaron 3292 ops
  **fail-closed** sin colgarse, y la **recuperación** volvió a 96 tx/s con **0 errores** (el pool
  se auto-sanó, sin reiniciar).
- ² red: latencia err 0 · corte err 3292 (esperado, fail-closed) · recuperación err 0.
- ³ deadlock: **sin** reintento afloran los deadlocks (16 errores, fail-closed); **con** la capa de
  resiliencia se absorben del todo (**0 errores**). Verdad del servidor: `pg_stat_database.deadlocks`.

Transacción de carga: `AbrirSesion` → `BEGIN` → `UPDATE` 1 MiB (`bytea`) → `SELECT` que **lee** el
1 MiB de vuelta y verifica identidad + payload → `COMMIT`, vía `ClienteGo.EnTransaccion`.

---

## 3. Cómo aborda el producto los problemas de rendimiento de BD

| Problema | Síntoma | Qué hace el stack GO | Palanca operativa |
|---|---|---|---|
| **CPU saturada** | latencia ↑, throughput ↓ | pool acota la concurrencia hacia la BD (cola); sin fuga ni corrupción | bajar `maximumPoolSize` (menos contención) · escalar réplicas de lectura |
| **Memoria** | caché fría, más I/O | correcto bajo RAM acotada; credencial dinámica fresca por física | `work_mem`/`shared_buffers` del motor · subir RAM · pool más chico |
| **Disco / IOPS** | p95 ↑ en lecturas frías | tx cortas, sin retener identidad; degrada parejo | storage con más IOPS · índices · particionado · caché de app |
| **Red** (latencia) | p95 ↑ | correcto; solo más lento | timeouts por comando · acercar app↔BD |
| **Red** (corte) | conexiones muertas | **fail-closed**; el pool **descarta** físicas muertas (sonda de vida = SET del propagador) y crea frescas → **auto-recuperación** | `Command Timeout` acotado · readiness/healthcheck |
| **Deadlocks** | víctimas abortadas `40P01` | **reintento idempotente** con backoff+jitter que des-colisiona → se absorben; sin reintento, fail-closed | tuning de `PoliticaReintento` (MaxIntentos/backoff) · ordenar accesos |
| **Picos de carga** | saturación | pool **redimensionable en caliente** (`Redimensionar`) sin cortar conexiones vivas (ADR-018) | subir el tope del pool al vuelo |

**Resiliencia (`PoliticaReintento` + `ClienteGo.EnTransaccion`)**: clasifica transitorios por
`DbException.SqlState` (portable, sin acoplar a un driver), reintenta con backoff exponencial +
jitter, cada intento es sesión+transacción **fresca** con rollback limpio (el pool no se envenena),
y al agotar lanza `ReintentosAgotadosException` (fail-closed). El trabajo debe ser **idempotente**.

**Observabilidad (ADR-019, OTel)**: throughput, p50/p95/p99, errores por SQLSTATE y deadlocks del
servidor son las señales para elegir las palancas de arriba.

**Paridad Java≡.NET**: la resiliencia existe en ambos stacks — `PoliticaReintento` +
`ClienteGo.enTransaccion`/`EnTransaccion` (clasificación por SQLSTATE: Java `SQLException.getSQLState()`,
.NET `DbException.SqlState`). La **auto-sanación del pool** en Java es **inherente a HikariCP** (valida
la conexión al prestarla con `isValid` y expulsa las muertas); el pool custom de .NET la implementa
explícitamente (`PoolPorClave.Descartar`). El arnés de certificación corre sobre .NET.

---

## 4. Honestidad sobre el entorno

Ejecutado en **Docker Desktop / WSL2** (no es un banco de producción):
- **CPU y memoria** se acotan con **cgroups** (fiable).
- El **tope duro de IOPS de disco** NO es fiable aquí (overlay/virtiofs lo ignoran); por eso la
  presión de disco se fuerza por **inanición de caché** (RAM acotada + working set ≫ caché), que es
  presión de I/O real aunque no un cap exacto de IOPS. Para cifras de IOPS exactas: banco
  bare-metal / managed.
- Los números son **indicativos** (comparación relativa + validación de corrección), no cifras de
  producción.

---

## 5. Reproducir

```bash
cd modules/go-sdk/cert/dotnet
dotnet run -c Release                 # núcleo: baseline, cpu, memoria, disco, red, deadlock
dotnet run -c Release -- extra        # extra: carga-grande (8 MiB), saturacion (128w), soak (90s)
dotnet run -c Release -- deadlock     # un escenario: baseline|cpu|memoria|disco|red|deadlock|carga-grande|saturacion|soak
```

Requisitos: .NET SDK 10, Docker Desktop. Imágenes: `postgres:16-alpine`,
`ghcr.io/shopify/toxiproxy:2.9.0` (Testcontainers las descarga).

---

## 6. Certificación multiproceso del cupo con relevo (P0-01/02)

Criterio fijado de antemano:

- **Montaje.** Cuatro pools, cada uno en su propio proceso del sistema operativo: dos Java (`java/`, `TrabajadorCupo`) y dos .NET (el mismo `GoSdkCert` con `trabajador-cupo`).
  - Todos usan un mismo Valkey y un mismo PostgreSQL, y comparten el cupo de la empresa `cert`, de 8 conexiones.
  - Cada pool llega a la BD y a Valkey por su propio proxy de Toxiproxy.
  - El orquestador corre el conciliador, que es el que releva.
- **Fallas**, en este orden:
  1. `j1` pierde Valkey, pero sigue llegando a la BD.
  2. `n1` queda aislado de la BD y de Valkey, y después vuelve la red.
  3. `kill -9` de `j2`. Después arranca una instancia nueva de `j2`.
  4. `kill -9` de `n2`.
- **Medida.** Cada 25 ms se cuentan en `pg_stat_activity` las conexiones abiertas de verdad, filtradas por la marca de sesión (`application_name`) de los cuatro pools.
- **Pasa si** se cumple todo lo siguiente:
  - Ninguna muestra supera el cupo.
  - `n1`, `j2` y `n2` quedan relevados.
  - Tras el relevo, ningún zombi abre una sesión nueva, es decir, no vuelve a contar.
  - La instancia nueva de `j2` atiende.
  - Los demás pools siguen atendiendo.

El resultado sale en una línea `RESULTADO PASS` o `RESULTADO FAIL`.

```bash
# go-adapters con el relevo, antes de armar el jar del pool Java
mvn -f modules/go-adapters/java/pom.xml install -DskipTests
mvn -f modules/go-sdk/cert/java/pom.xml package
cd modules/go-sdk/cert/dotnet
GO_CERT_MULTIPROCESO=1 dotnet run -c Release -- multiproceso
```

Sin `GO_CERT_MULTIPROCESO=1` no corre, y CI no lo lanza.

- **Duración:** unos 2 a 3 minutos.
- **Memoria:** alrededor de 1,5 GB. Cada JVM corre con `-Xmx256m` y cada pool .NET ocupa unos 100 MB; PostgreSQL, Valkey y Toxiproxy suman unos 300 MB.
- **Bitácoras:** la salida de cada pool queda en `%TEMP%/go-cert-multiproceso-*`.

La rotación de credenciales propias del runtime bajo carga (P0-04) se certifica en `go-adapters`: `RotacionRuntimeCargaTest` en Java y `RotacionRuntimeCargaE2E` en .NET, con `GO_CERT_ROTACION_CARGA=1`.
