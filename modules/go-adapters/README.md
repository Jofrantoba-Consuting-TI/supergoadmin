# go-adapters — adaptadores Control-Out de infraestructura

Implementaciones **reales** de los puertos de [`go-contracts`](../go-contracts/README.md) sobre infraestructura concreta. Son **reemplazos directos** de los dobles en memoria de [`go-control-plane`](../go-control-plane/README.md): se cambian en la composición raíz **sin tocar Process** (ADR-001 MPC-Limpio). Depende solo de `go-contracts` + `go-crypto`.

## Adaptadores

| Adaptador | Puerto | Infra | Estado |
| --- | --- | --- | --- |
| `valkey.RegistroConcesionValkey` | `RegistroConcesion` | **Valkey** (Jedis) | ✅ probado (Testcontainers 4/4) |
| `valkey.ListaRevocacionValkey` | `ListaRevocacion` | **Valkey** (Jedis) | ✅ probado (Testcontainers 3/3) — **T1/INC-02** |
| `openbao.ProveedorCredencialOpenBao` | `ProveedorCredencial` | **OpenBao** motor `database` | ✅ probado (Testcontainers 2/2 + 2 ruta) |
| `jdbc.FuenteDatosMultiTenantHikari` | `FuenteDatosMultiTenant` | **HikariCP** + OpenBao | ✅ probado (Testcontainers 1/1) — **T2/INC-02** |
| `cache.RegistroConcesionCache` | `RegistroConcesion` (decorador) | **Caffeine** (local) | ✅ probado (5/5, sin Docker) — **T4/INC-02** |
| `cupo.ControlCuposValkey` | `ControlCupos` | **Valkey** | ✅ [cupo por empresa y base](../../docs/gobierno/g1/paridad-sdk.md) |
| `RepositorioDefinicionPoolJdbc` · `…Valkey` | definición de pools | **PostgreSQL central** y Valkey | ✅ [definiciones centrales](../../docs/gobierno/g1/identidad-y-pools-centrales.md) |
| `VerificadorIdentidadJwt` | token del IdP | **JWKS** del IdP | ✅ [identidad por token](../../docs/gobierno/g1/identidad-y-pools-centrales.md) |
| `PublicadorTelemetriaOtel` y decoradores | telemetría | **OTel Collector** | ✅ [observabilidad](../go-observabilidad/README.md) |

### `RegistroConcesionValkey` (HAB-03)

- concesión **cifrada** (AES-256-GCM + AAD, `go-crypto`); valor = `[nonce][aadLen][aad][ciphertext]`;
- clave = **namespace + HMAC(kIndex, token)** — el token **nunca** es la clave (GO-01);
- TTL impuesto por Valkey (`SETEX`); al leer se revalida expiración (**fail-closed**).

Pruebas de integración (`valkey/valkey:8.1-alpine`): guarda/resuelve; **la clave es HMAC, no el token, y nada queda en claro**; **expira por TTL**; `revocar` elimina. Si Docker no está disponible, la clase se **aborta** (no rompe el build).

### `ListaRevocacionValkey` (HAB-07 · T1/INC-02)

Kill switch por **época**: guarda el instante de corte (monótono) por empresa y por (empresa, usuario). Revocar es O(1); la siguiente resolución ya ve el corte. Pruebas de integración (Valkey real, con `ProcesoConcesion` + `RevocarAcceso`): **revocar usuario propaga y deniega en < 5 s** (medido), **revocar empresa corta a todos**, **corte monótono**.

### `ProveedorCredencialOpenBao` (HAB-04)

- deriva la ruta de `Descriptor.secretoRef` (`openbao:database/creds/rol` → `database/creds/rol`);
- `GET /v1/{ruta}` con `X-Vault-Token`; devuelve `CredencialEfimera` con `username`/`password` dinámicos, `lease_id` y TTL (`lease_duration`);
- fail-closed ante respuesta ≠200 o sin credenciales; el secreto no se persiste.

Pruebas de integración (`openbao/openbao:2.2.0` + `postgres:16-alpine`, config equivalente a SPK-02): **emite credencial dinámica con lease**; **cada llamada emite un usuario distinto**. Más 2 pruebas rápidas de parseo de ruta (sin Docker).

## Walking skeleton contra infra real (HAB-05)

`FlujoDatosRealTest` cablea los **adaptadores reales** (OpenBao + PostgreSQL) con Process (`ProcesoDatasource` + `FuenteDatosMultiTenantJdbc` + `PropagadorIdentidadPostgres`, `AbridorConexion` = `DriverManager`) y abre una **conexión JDBC de verdad**. Verifica la hipótesis de INC-01 de extremo a extremo: la app **no maneja credenciales**; la conexión usa un **usuario efímero** de OpenBao (≠ admin); la **identidad del usuario final** queda propagada (`current_setting('go.usuario_final') = ana@empresa-a`); y la consulta respeta el **rol concedido** (`rol_app_lectura`). *(El pool con HikariCP llegó después; ver la sección siguiente.)*

## Rotación en caliente (T2 · INC-02)

`jdbc.FuenteDatosMultiTenantHikari` mantiene un **pool HikariCP** por (empresa, fuente, rol), respaldado por `jdbc.FuenteDinamicaDataSource`: cada conexión física nueva toma una **credencial dinámica fresca** de OpenBao. Así una **rotación de raíz** (`database/rotate-root`) **no corta** las conexiones vivas, y las nuevas usan credenciales nuevas. La identidad del usuario final se propaga en cada préstamo.

Prueba de integración (`RotacionEnCalienteTest`, OpenBao + PostgreSQL reales): con una conexión viva A, se **rota la raíz**, A **sigue funcionando**, y una conexión física nueva B usa un **usuario dinámico distinto**; ambas con identidad propagada. *(Reemplaza el `DriverManager` del esqueleto de INC-01; cierra el pendiente HikariCP de HAB-05.)*

## Sesión limpia al devolver la conexión

Antes de quedar ociosa, la conexión se deja como recién abierta: sin transacción, identidad, rol, ajustes ni tablas temporales de quien la usó. Si no se puede, se cierra. Qué queda sin limpiar en cada motor, costo y tiempos: [`paridad-sdk.md`](../../docs/gobierno/g1/paridad-sdk.md#limpieza-de-la-sesión-al-devolver-la-conexión).

## Rotación sin conexiones huérfanas

Al rotar (manual, programada o emergencia) cada réplica pasa a un pool de la **generación** nueva y drena el anterior; el plano de control corta lo que quede y comprueba **0 sesiones anteriores** en la BD. El cierre es configurable en cada rotación: esperar sin forzar, dar un límite o forzarlo después. Además, cada conexión se retira al 70–80 % del TTL de su credencial. Piezas: `RegistroGeneracionValkey`, `RevocadorCredencialOpenBao`, `TerminadorSesionesJdbc` / `TerminadorSesionesAdoNet` y `OpcionesRotacion`. En .NET exige `Pooling=false`. Diseño: [`rotacion-credenciales-bd.md`](../../docs/gobierno/diseno/rotacion-credenciales-bd.md).

## Tercer motor · SQL Server (INC-04)

`FlujoDatosSqlServerTest` ejerce el flujo rector en **SQL Server 2022** por los **mismos puertos** y el mismo Process: solo cambia el adaptador `PropagadorIdentidadSqlServer` (`sp_set_session_context`) y la forma de URL (`;databaseName=`). Verifica: usuario **least-privilege** (≠ `sa`), **identidad propagada** (`SESSION_CONTEXT`), consulta por `GRANT`. *Nota:* OpenBao 2.2.0 no trae `mssql-database-plugin`, así que la credencial llega por el **mismo puerto** `ProveedorCredencial` pero estática (dinámica = residual; el puerto no cambia).

## Segundo motor · MySQL (INC-03)

`FlujoDatosMysqlTest` ejerce el flujo rector en **MySQL 8** por los **mismos puertos** y el mismo Process que PostgreSQL: solo cambia el adaptador `PropagadorIdentidadMysql` (`SET @go_usuario_final = ?`) y la config del motor OpenBao (`mysql-database-plugin`). Verifica: conexión sin credenciales, **usuario dinámico** (≠ admin), **identidad propagada** y consulta por `GRANT`. Evidencia del diseño **agnóstico al motor** (ADR-001 / D3): `go-contracts` y `go-control-plane/proceso` **no cambian**.

## Caché local (T4 · INC-02)

`cache.RegistroConcesionCache` decora un `RegistroConcesion` con **Caffeine**: acelera `resolver` (evita descifrar/consultar el almacén), con **TTL ≤ vigencia** por entrada e invalidación *write-through* en `guardar`/`revocar`. **Nunca sirve una concesión revocada**: la caché solo guarda el dato; la **decisión de revocación la sigue tomando Process en fresco** tras el acierto. Pruebas (sin Docker): acierto evita el almacén; miss carga y luego acierta; revocada no se sirve pese a estar cacheada; `revocar` invalida; TTL no sirve caducada.

**Pruebas del módulo:** resultados vigentes en [`paridad-sdk.md`](../../docs/gobierno/g1/paridad-sdk.md#evidencia).

## Paridad .NET

`dotnet/` tiene los mismos adaptadores, incluidos cupo por empresa y base (`Cupo.cs`), caché local (`Cache.cs`) y transporte TLS o en claro por canal (`Transporte.cs`). Equivalencias, diferencias y evidencia: [`paridad-sdk.md`](../../docs/gobierno/g1/paridad-sdk.md).

## Toolchain

```bash
cd modules/go-adapters/java && mvn test   # requiere Docker para las pruebas de integración
cd modules/go-adapters/tests && dotnet test       # unitarias .NET
cd modules/go-adapters/tests-e2e && dotnet test   # .NET contra servidores reales (Docker)
```
