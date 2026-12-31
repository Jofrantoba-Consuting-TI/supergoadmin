# go-control-plane — plano de control (Process + Control-Out)

Implementa los **casos de uso (Process)** de GO y sus **adaptadores Control-Out**, sobre los puertos de [`go-contracts`](../go-contracts/README.md) y la criptografía de [`go-crypto`](../go-crypto/README.md) (ADR-001 MPC-Limpio).

> **Capas JONAxMPC** (patrón de la casa): la capa de casos de uso es **`Proceso*`** (`ProcesoConcesion`/`ProcesoDatasource`/`ProcesoAuditoria`), **no `Servicio*`** — `Servicio`/`@Service` es otra capa (lógica de dominio por entidad). Los adaptadores *driven* cumplen el rol **Repository** vía puertos. El acceso a BD solo ocurre en esa capa, nunca en Process (verificado por ArchUnit).

## Slices (probados · [resultados vigentes](../../docs/gobierno/g1/paridad-sdk.md#evidencia))

### S1 · EmitirConcesión ✅

| Pieza | Anillo | Qué hace |
| --- | --- | --- |
| `ProcesoConcesion` | **Process** | `emitir` (token opaco ≥256 bits + concesión), `resolver` (**fail-closed**), `revocar`. No conoce Valkey/OpenBao/cripto. |
| `RegistroConcesionCifradoEnMemoria` | **Control-Out** | guarda la concesión **cifrada** (AES-256-GCM + AAD) bajo **HMAC(kIndex, token)** — el token **no** es la llave (GO-01). TTL como `GETEX`. |

Pruebas: emite/resuelve; **token≠llave** y nada en claro; token desconocido no resuelve; revocación corta; **expirada → fail-closed**.

### S2 · ResolverDatasource ✅

| Pieza | Anillo | Qué hace |
| --- | --- | --- |
| `ProcesoDatasource` | **Process** | `resolver(empresa, rol)` → `PlanConexion` (descriptor + credencial efímera). Habla por puertos `RepositorioDescriptor` y `ProveedorCredencial`; no conoce el motor ni OpenBao. |
| `FuenteDatosMultiTenantJdbc` | **Control-Out** | recibe la **`Concesion`** (`getConnection(Concesion)`), abre con la **credencial dinámica del proveedor**, borra el secreto al terminar, propaga la identidad (S3) y **rechaza `getConnection(user,pass)`** (**GO-08**). |

Pruebas: resuelve descriptor+credencial y arma la URL JDBC; **abre con la credencial dinámica, no del llamador**; **borra el secreto** tras abrir; **rechaza credenciales del llamador (GO-08)**; sin descriptor → falla.

> La identidad del **usuario final** se propaga en **S3** (no en S2): aquí se resuelve la **credencial del pool** `(empresa, rol)`.

### S3 · PropagarIdentidad ✅

| Pieza | Anillo | Qué hace |
| --- | --- | --- |
| `PropagadorIdentidadPostgres` | **Control-Out** | propaga la identidad del usuario final al GUC `go.usuario_final` (`set_config(?, ?, false)`, **parametrizado**) para RLS; `revertir` limpia toda la sesión para que el pool no herede nada. Hay uno por motor, y `PropagadorIdentidadMultimotor` elige según la base. Cableado en `FuenteDatosMultiTenantJdbc` tras abrir (**fail-closed**). |

Pruebas: aplica **parametrizado** (valor por `?`, no concatenado); **identidad maliciosa es dato, no SQL**; identidad vacía → fail-closed; `revertir` limpia la sesión; la fuente **propaga al abrir**.

### S4 · PublicarAuditoría ✅

| Pieza | Anillo | Qué hace |
| --- | --- | --- |
| `ProcesoAuditoria` | **Process** | `registrar(empresa, usuarioFinal, acción, recurso)` → evento **encadenado por HMAC-SHA-256** (`go-crypto`): el hash depende de los campos y del hash previo. `verificarCadena` detecta manipulación o reorden. |
| `PublicadorAuditoriaEnMemoria` | **Control-Out** | almacén append-only (dev/test); en prod, tabla WORM. |

Pruebas: encadena y **verifica**; **manipular un evento rompe** la cadena; **reordenar rompe** el enlace; clave distinta no verifica.

### Tracer bullet E2E + HAB-06 (arquitectura) ✅

- `FlujoRectorE2ETest`: cose **S1→S4** de extremo a extremo (sin infra) — token opaco → resolver concesión → conexión sin credenciales de la app + identidad propagada → auditoría atribuida y encadenada; invariantes: la app no aporta credenciales y el token no va en claro.
- `ArquitecturaMpcLimpioTest` (**HAB-06**, ArchUnit): falla si Process depende de `adaptador`, si Process usa algo fuera de contratos/cripto/JDK, o si JPA cruza el núcleo (ARQ-03).

### T1 · RevocarAcceso (INC-02) ✅

| Pieza | Anillo | Qué hace |
| --- | --- | --- |
| `RevocarAcceso` | **Process** | `revocarUsuario` / `revocarEmpresa` (kill switch) — registra el corte en `ListaRevocacion` y lo **audita**. |
| `ProcesoConcesion.resolver` | **Process** | ahora también deniega si la concesión fue **revocada**: emitida en o antes del corte de su empresa/usuario (**época**, fail-closed). |
| `ListaRevocacionEnMemoria` | **Control-Out** | corte monótono por empresa y por (empresa, usuario). |

Pruebas: revocar usuario corta **solo** sus concesiones; revocar empresa **corta todas**; concesión **emitida después** del corte sigue viva (época); revocación **auditada**. Propagación medida **< 5 s** en el adaptador Valkey real ([`go-adapters`](../go-adapters/README.md)).

### T3 · AutorizarOperación (INC-02) ✅

| Pieza | Anillo | Qué hace |
| --- | --- | --- |
| `AutorizarOperacion` | **Process** | **decisor de acceso**: `permite(concesión, operación)` / `exigir(...)`. Consulta la política del rol y decide aquí (frontera única); **default-deny**; **audita la negación**. |
| `RepositorioPoliticaEnMemoria` | **Control-Out** | operaciones permitidas por (empresa, rol); solo datos. |

Pruebas: el **2.º rol tiene permisos distintos** (`lectura`=SELECT vs `escritura`=SELECT/INSERT/UPDATE/DELETE); rol sin política → **deniega por defecto**; **negación auditada** (y una permitida no audita); `exigir` lanza `AccesoDenegadoException`.

## Dependencias

`go-contracts:0.1.0` y `go-crypto:0.1.0` (instálalos antes: `mvn install -Dmaven.test.skip=true` en cada uno).

```bash
cd modules/go-control-plane/java && mvn test
```

## Estado

Los adaptadores reales están en [`go-adapters`](../go-adapters/README.md), y el plano de control tiene su versión .NET en `dotnet/`. Falta un publicador de auditoría que **guarde** los eventos (hoy solo en memoria) y la API de administración. Lo que hay que decidir está en la guía de revisión.
