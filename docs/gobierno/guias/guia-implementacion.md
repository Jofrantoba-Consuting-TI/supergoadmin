# Guía de implementación — integrar GO en un proyecto real

> **Audiencia:** equipos de TI (ARQ, SEG, BE/NET, OPS/DBOps) que van a **adoptar el broker GO** en una aplicación real.
> **Alcance de esta guía:** el **grado G1 · SDK** (lo construido y verificado). Para G2 (sidecar) y G3 (gateway) ver `../tempo-entrega.md` y [ADR-004](../adr/ADR-004-sidecar-plano-datos-local.md); el patrón de uso desde la app es el mismo, cambia dónde corre el plano de control.
> **Prerrequisito de lectura:** `guia-ti.md` (arquitectura MPC-Limpio) y el glosario de `README.md`.

Esta guía es un **paso a paso ejecutable**: al terminarla tu aplicación obtiene conexiones a la base de datos **sin llevar credenciales en el artefacto**, con la **identidad del usuario final propagada** al motor (para RLS) y **auditoría por usuario**. Todo el código que aparece son firmas **reales** del repositorio (`modules/`), no pseudocódigo.

---

## 0. Qué vas a construir (modelo mental en una página)

GO parte en dos planos y nunca los mezcla:

- **Plano de control** — decide *quién puede qué y hasta cuándo*. Emite **concesiones** (autorizaciones efímeras), resuelve **descriptores** (a qué BD), pide **credenciales dinámicas** al gestor de secretos, propaga **identidad**, aplica **política**, lleva **auditoría** y opera el **kill switch**.
- **Plano de datos** — solo presta **conexiones físicas** a la BD. No decide nada.

El contrato entre tu app y GO es **un método**:

```java
// modules/go-contracts … puerto/FuenteDatosMultiTenant.java
Connection getConnection(Concesion concesion);   // y NADA de getConnection(user, pass): eso lanza excepción (GO-08)
```

La `Concesion` **no lleva secretos** — solo *a quién, a qué empresa/rol y hasta cuándo*:

```java
// puerto … dto/Concesion.java
record Concesion(String idConcesion, String empresa, String rol,
                 String usuarioFinal, Instant emitidaEn, Instant expiraEn) {}
```

Dos flujos componen todo el sistema:

| Flujo | Caso de uso (Process) | Qué hace |
| --- | --- | --- |
| **Emisión** | `ProcesoConcesion.emitir(empresa, rol, usuarioFinal, ttl)` | crea la concesión, genera un **token opaco** (≥256 bits) y la guarda **cifrada** en el registro distribuido |
| **Acceso** | `FuenteDatosMultiTenant.getConnection(concesion)` | resuelve descriptor → pide credencial efímera → abre el pool → **propaga identidad** → entrega `Connection` |

Los **8 puertos** (contratos) y los adaptadores que los implementan:

| Puerto (contrato) | Adaptador de referencia (G1) | Infra |
| --- | --- | --- |
| `RegistroConcesion` | `RegistroConcesionValkey` | Valkey |
| `ListaRevocacion` | `ListaRevocacionValkey` | Valkey |
| `RepositorioDescriptor` | *tuyo* (tabla/config) | tu catálogo |
| `ProveedorCredencial` | `ProveedorCredencialOpenBao` | OpenBao/Vault |
| `PropagadorIdentidad` | `PropagadorIdentidad{Postgres,Mysql,SqlServer,Oracle}` | el motor |
| `FuenteDatosMultiTenant` | `FuenteDatosMultiTenantHikari` | HikariCP |
| `PublicadorAuditoria` | *tuyo* (→ SIEM) | tu SIEM |
| `RepositorioPolitica` | *tuyo* (tabla/config) | tu catálogo |

> **Lo agnóstico es el núcleo; lo específico son los adaptadores.** Cambiar de motor = cambiar el `PropagadorIdentidad` y el `motor` del `Descriptor`. Nada más del núcleo cambia.

---

## 1. Prerrequisitos de infraestructura

| Pieza | Para qué | Mínimo | Referencia |
| --- | --- | --- | --- |
| **Gestor de secretos** | credenciales **dinámicas** por conexión (no estáticas en la app) | OpenBao 2.2+ / Vault, motor `database` | [ADR-016](../adr/ADR-016-gestor-secretos-openbao.md) |
| **Valkey** (o Redis) | registro distribuido de concesiones + kill switch + cupo | Valkey 7+ | [ADR-013](../adr/ADR-013-registro-valkey-concesiones.md) |
| **BD destino** | el dato; con un **rol de grupo** de solo-los-permisos-necesarios y **RLS** si quieres aislamiento por fila | PostgreSQL / MySQL / SQL Server / Oracle | — |
| **Llaves simétricas** | sellar la concesión y derivar el índice ciego (GO-SYM-1) | 2 llaves de **32 bytes** (sello + índice) | [ADR-015](../adr/ADR-015-go-crypto-perfil-simetrico.md) |
| **JDK / .NET** | ejecutar el SDK | Java 21 (o .NET 10 con la paridad GO-13) | — |

**Entorno de laboratorio listo para calcar:** `labs/spk-02-openbao-pg/` trae `docker-compose.yml` + `run-spk-02.sh` + `sql/init.sql`. Levanta OpenBao + PostgreSQL ya cableados; úsalo como plantilla de tu aprovisionamiento real.

> ⚠️ **Las llaves y tokens del laboratorio NO son secretos de producción.** En real: las 2 llaves de 32 bytes viven en el gestor de secretos (no en el artefacto ni en el repo), el token de OpenBao es de una AppRole/política acotada, y la BD no usa `sslmode=disable`.

---

## 2. Dependencias

Tu aplicación depende de los módulos GO (Maven, Java 21):

```xml
<dependency><groupId>com.jofrantoba.go</groupId><artifactId>go-contracts</artifactId></dependency>
<dependency><groupId>com.jofrantoba.go</groupId><artifactId>go-control-plane</artifactId></dependency>
<dependency><groupId>com.jofrantoba.go</groupId><artifactId>go-adapters</artifactId></dependency>
<dependency><groupId>com.jofrantoba.go</groupId><artifactId>go-crypto</artifactId></dependency>
```

- **`go-contracts`** — los 8 puertos y los DTO. Tu código de negocio solo debería ver esto.
- **`go-control-plane`** — los casos de uso (`Proceso*`) y los propagadores por motor.
- **`go-adapters`** — Hikari, Valkey, OpenBao, cupo.
- **`go-crypto`** — `GoSym1` (AES-256-GCM + HMAC blind index).

Mapa de módulos: [`../../../modules/README.md`](../../../modules/README.md).

---

## 3. Aprovisionar la base de datos destino

GO **no** se conecta con un superusuario. Crea un **rol de grupo sin login** con exactamente los permisos que el rol de negocio necesita; los usuarios dinámicos de OpenBao heredarán de él. Ejemplo real (PostgreSQL, de `labs/spk-02-openbao-pg/sql/init.sql`):

```sql
-- Rol de grupo (NOLOGIN) que heredan los usuarios dinámicos: SOLO lectura.
CREATE ROLE rol_app_lectura NOLOGIN;
GRANT CONNECT ON DATABASE appdb TO rol_app_lectura;
GRANT USAGE  ON SCHEMA public   TO rol_app_lectura;
GRANT SELECT ON ALL TABLES IN SCHEMA public TO rol_app_lectura;
ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT ON TABLES TO rol_app_lectura;
```

Si quieres **aislamiento por fila** (una empresa no ve filas de otra, un usuario solo las suyas), añade una política RLS que lea la identidad que GO propaga (ver §6):

```sql
ALTER TABLE t_demo ENABLE ROW LEVEL SECURITY;
CREATE POLICY p_usuario ON t_demo
  USING (propietario = current_setting('go.usuario_final', true));
```

---

## 4. Aprovisionar el gestor de secretos (OpenBao)

Configura el **motor `database`** con un rol dinámico que emite usuarios efímeros que heredan `rol_app_lectura`. Pasos reales (de `run-spk-02.sh`):

```bash
# 1) habilitar el motor database
bao secrets enable -path=database database

# 2) apuntar al PostgreSQL y rotar la raíz de inmediato (el admin inicial queda obsoleto)
bao write database/config/pg-lab \
  plugin_name=postgresql-database-plugin \
  allowed_roles="rol-empresa-a" \
  connection_url="postgresql://{{username}}:{{password}}@pg-host:5432/appdb"
bao write -f database/rotate-root/pg-lab

# 3) definir el rol dinámico: crea un usuario temporal que hereda el rol de grupo, con TTL
bao write database/roles/rol-empresa-a db_name=pg-lab \
  creation_statements="CREATE ROLE \"{{name}}\" LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}' IN ROLE rol_app_lectura;" \
  revocation_statements="DROP ROLE IF EXISTS \"{{name}}\";" \
  default_ttl=15m max_ttl=1h
```

La **ruta** `database/creds/rol-empresa-a` es lo que pondrás en el `Descriptor.secretoRef` (ver §5), con el prefijo `openbao:`.

> **Rotación de raíz sin cortar conexiones vivas (T2/INC-02):** `FuenteDatosMultiTenantHikari` respalda cada pool con `FuenteDinamicaDataSource`, que pide **credenciales frescas al crear cada conexión física**. Rotar la raíz de OpenBao no mata las conexiones ya abiertas; las nuevas simplemente usan la credencial nueva.

---

## 5. Descriptores: decirle a GO a qué BD va cada (empresa, rol)

Implementa `RepositorioDescriptor` sobre tu catálogo (una tabla, un config, lo que uses). El `Descriptor` es:

```java
// dto/Descriptor.java
record Descriptor(String idDescriptor, String empresa, String rol,
                  String motor,         // POSTGRESQL | MYSQL | SQLSERVER | ORACLE
                  String host, int puerto, String baseDatos,
                  String modoIdentidad, // SET_ROLE | PROXY | SET_SESSION_AUTHORIZATION
                  String secretoRef) {} // REFERENCIA al secreto, p.ej. "openbao:database/creds/rol-empresa-a"
```

```java
RepositorioDescriptor descriptores = (empresa, rol) -> {
    if (empresa.equals("empresa-a") && rol.equals("lectura"))
        return Optional.of(new Descriptor("desc-1", "empresa-a", "lectura", "POSTGRESQL",
                "pg-host", 5432, "appdb", "SET_ROLE",
                "openbao:database/creds/rol-empresa-a"));
    return Optional.empty();   // no encontrado ⇒ DescriptorNoEncontradoException (fail-closed)
};
```

> `secretoRef` es **una referencia, nunca el secreto**. El `ProveedorCredencialOpenBao` extrae la ruta tras `openbao:` y pide la credencial dinámica.

---

## 6. Composición raíz: cablear el broker (una sola vez, al arrancar)

Esta es la pieza central. Aquí **ensamblas** los adaptadores reales con el núcleo. Dos variantes según necesites pool o no.

### 6.1 Variante con pool (producción) — `FuenteDatosMultiTenantHikari`

```java
// --- infraestructura ---
ProveedorCredencial proveedor =
        new ProveedorCredencialOpenBao(new SesionOpenBao(URI.create("https://openbao:8200"),
                identidad, "prod.miapp.api", Duration.ofSeconds(5)));   // con certificado; solo en laboratorio, (url, token)
PropagadorIdentidad propagador = new PropagadorIdentidadPostgres();   // por motor

// --- el broker: un pool HikariCP por (empresa, rol), tamaño inicial p.ej. 10 ---
FuenteDatosMultiTenant fuente =
        new FuenteDatosMultiTenantHikari(descriptores, proveedor, propagador, 10);
```

`getConnection(concesion)` hace, en cada préstamo: toma el pool de `(empresa, rol)` (lo crea perezosamente la primera vez) → obtiene una conexión → **propaga la identidad del usuario final** sobre ella. Firma real:

```java
public FuenteDatosMultiTenantHikari(RepositorioDescriptor descriptores, ProveedorCredencial proveedor,
                                    PropagadorIdentidad propagador, int tamanoPool)
```

### 6.2 Variante sin pool (mínima, 1 conexión por petición) — `FuenteDatosMultiTenantJdbc`

Útil para pruebas o cargas bajas. Es el *walking skeleton* real de INC-01:

```java
var servicio = new ProcesoDatasource(descriptores, proveedor);         // Process
FuenteDatosMultiTenant fuente = new FuenteDatosMultiTenantJdbc(
        servicio,
        (url, usuario, secreto) -> DriverManager.getConnection(url, usuario, new String(secreto)),
        new PropagadorIdentidadPostgres());
```

> El `AbridorConexion` (la lambda) es **tu borde**: ahí añades parámetros del driver (SSL/`encrypt`, timeouts). El núcleo deriva la URL base por motor (`PlanConexion.jdbcUrl()`); los parámetros de seguridad los pone el borde, no el núcleo.

### 6.3 Identidad propagada, por motor

El **único** adaptador que cambia entre motores. Lo que hace cada uno sobre la conexión ya abierta:

| Motor | `aplicar(...)` (parametrizado, el usuarioFinal es dato, nunca SQL) | Lo lee la política con |
| --- | --- | --- |
| PostgreSQL | `select set_config('go.usuario_final', ?, false)` | `current_setting('go.usuario_final')` |
| MySQL | `SET @go_usuario_final = ?` | vistas/triggers leen `@go_usuario_final` |
| SQL Server | `EXEC sp_set_session_context @key=N'go_usuario_final', @value=?` | `SESSION_CONTEXT(N'go_usuario_final')` |
| Oracle | `DBMS_SESSION.SET_IDENTIFIER(?)` (*client identifier*) | `SYS_CONTEXT('USERENV','CLIENT_IDENTIFIER')` |

`revertir(conexion)` deja la sesión como recién abierta **al devolver la conexión al pool** (regla **GO-10**): sin identidad, transacción, rol ni tablas temporales del usuario anterior. Si no puede, la conexión se cierra. **Tu código no debe contar con ajustes hechos en un préstamo anterior**: ponlos en la cadena de conexión o en cada préstamo. Qué limpia y qué queda en cada motor: [paridad-sdk](../g1/paridad-sdk.md#limpieza-de-la-sesión-al-devolver-la-conexión). El propagador es **fail-closed**: si falta `usuarioFinal`, lanza excepción (no abre sin identidad).

---

## 7. Ciclo de vida de la concesión (emitir · resolver · revocar)

### 7.1 Registro distribuido y emisión

```java
JedisPooled jedis = new JedisPooled("valkey", 6379);
// kIndex y kSeal: 2 llaves de 32 bytes DEL GESTOR DE SECRETOS (no del código)
RegistroConcesion registro = new RegistroConcesionValkey(jedis, kIndex, kSeal, "go:conc:");
ListaRevocacion revocaciones = new ListaRevocacionValkey(jedis, "go:rev:");

ProcesoConcesion concesiones = new ProcesoConcesion(registro, revocaciones);

// Al autenticar al usuario final en tu app, emites su concesión:
ResultadoEmision r = concesiones.emitir("empresa-a", "lectura", "ana@empresa-a", Duration.ofMinutes(15));
String tokenParaLaApp = r.tokenOpaco();   // esto viaja a la sesión/cliente; NUNCA la concesión en claro
```

El token es **opaco** (256 bits aleatorios). El adaptador lo convierte en un **índice ciego** (HMAC) y guarda la concesión **cifrada**; en Valkey nunca hay token en claro ni concesión en claro.

### 7.2 Resolver (en cada petición entrante) — **fail-closed**

```java
Optional<Concesion> c = concesiones.resolver(tokenDeLaPeticion);
// vacío si: no existe, ya expiró, o fue revocada (kill switch). Ante duda: NIEGA.
```

### 7.3 Revocar (kill switch, propagación < 5 s — GO-18)

```java
RevocarAcceso killSwitch = new RevocarAcceso(revocaciones, auditoria);   // auditoría opcional
killSwitch.revocarUsuario("empresa-a", "ana@empresa-a");  // o revocarEmpresa("empresa-a")
```

Revocar es **O(1) e inmediato** (mecanismo de **época**: registra un instante de corte; toda concesión emitida en o antes del corte queda revocada). No hay que enumerar tokens.

---

## 8. Autorización por operación (default-deny)

GO decide el acceso en **Process** (frontera de confianza única). La política solo **provee datos**; la **decisión** vive en el caso de uso:

```java
RepositorioPolitica politicas = (empresa, rol) ->
        rol.equals("lectura") ? Set.of("CONSULTAR_SALDO", "LISTAR") : Set.of();  // sin política ⇒ nada

AutorizarOperacion autorizar = new AutorizarOperacion(politicas, auditoria);

autorizar.exigir(concesion, "CONSULTAR_SALDO");   // lanza AccesoDenegadoException si no está permitido
```

**Default-deny**: un rol sin política no permite nada. **La negación se audita.**

---

## 9. Cupo cluster-wide (techo de conexiones por empresa y base, entre réplicas)

Al escalar réplicas, cada una tiene su propio pool — el techo **global** por empresa y base se gobierna con el **cupo** (permisos compartidos en Valkey), que se pasa al pool:

```java
ControlCupos cupos = new ControlCuposValkey(jedis, /*límite por empresa y base*/ 50, "go:"); // el mismo en todos los servicios
var fuente = new FuenteDatosMultiTenantHikari(descriptores, proveedor, propagador, 10,
        ModoTransporte.TLS, materialTls, rotacion, OpcionesCupo.porDefecto(cupos));
```

Cada conexión **abierta** en la BD ocupa un permiso, también si está ociosa. Con el cupo lleno, las demás réplicas ceden conexiones; si en 5 s no hay lugar → `CupoAgotadoException` (**fail-closed**, no abre de más). Los permisos de una réplica caída vencen solos. Reglas de uso y medición: [paridad-sdk](../g1/paridad-sdk.md). Decisión: [ADR-018](../adr/ADR-018-estrategia-de-pooling-por-grado.md).

---

## 10. Auditoría encadenada (tamper-evident)

```java
ProcesoAuditoria auditoria = new ProcesoAuditoria(publicadorHaciaTuSIEM, claveCadena32);
auditoria.registrar("empresa-a", "ana@empresa-a", "CONSULTAR_SALDO", "cuenta:123");
```

Cada evento encadena con el anterior por **HMAC-SHA-256**: alterar, borrar o reordenar un evento **rompe la cadena** de forma detectable. Verificable con `ProcesoAuditoria.verificarCadena(clave, eventos)`.

---

## 11. Cómo lo usa tu aplicación (el patrón en un endpoint)

Juntando todo, el flujo en una petición real:

```java
// 1) resolver la concesión del token de la sesión (fail-closed)
Concesion concesion = concesiones.resolver(tokenDeSesion)
        .orElseThrow(() -> new NoAutorizado("sesión inválida o expirada"));

// 2) autorizar la operación concreta (default-deny, audita la negación)
autorizar.exigir(concesion, "CONSULTAR_SALDO");

// 3) obtener conexión — SIN credenciales, con identidad propagada — y usarla con try-with-resources
try (Connection c = fuenteConCupo.getConnection(concesion);
     PreparedStatement ps = c.prepareStatement("select saldo from cuentas where id = ?")) {
    ps.setLong(1, cuentaId);
    // ... la RLS del motor ya filtra por go.usuario_final = ana@empresa-a
}
// al cerrar: se limpia la sesión y la conexión vuelve al pool; su lugar en el cupo se libera cuando se cierra de verdad
```

Tu código de negocio **nunca** ve una credencial de BD, **nunca** construye una URL con usuario/clave, y **nunca** llama `getConnection(user, pass)` (lanza excepción por diseño — **GO-08**; las credenciales son dinámicas y efímeras por lease/TTL — **GO-15**).

---

## 12. Operación en producción

| Necesidad | Cómo | Nota |
| --- | --- | --- |
| **Subir/bajar el pool en caliente** | `hikari.redimensionar(empresa, rol, nuevoMax)` | sin recrear el pool ni cortar conexiones vivas (ADR-018) |
| **Tras rotar la raíz de OpenBao** | `hikari.reciclar(empresa, rol)` | evicta ociosas; las nuevas toman credencial fresca |
| **Techo global por empresa y base** | `ControlCuposValkey` (§9) | el pool por réplica **no** es el techo; el cupo sí |
| **Ver el máximo actual** | `hikari.maximoActual(empresa, rol)` | para monitoreo/autoscaling |
| **Cerrar limpio** | `hikari.close()` | cierra todos los pools |
| **Observabilidad (OTel)** | `ClienteGo…telemetria(…)` exporta logs vía OTel Collector ([uso](../../../modules/go-observabilidad/README.md)); métricas y trazas, pendientes | no-fuga de secretos: redacción estructural + allow-list `go.*` ([ADR-019](../adr/ADR-019-observabilidad-opentelemetry.md)) |

Validación de resiliencia ya ejecutada (caos real sobre Valkey/OpenBao/BD): [`../g1/rendimiento-g4.md`](../g1/rendimiento-g4.md).

---

## 13. Checklist de puesta en producción

**Seguridad (no negociable):**
- [ ] Las **2 llaves de 32 bytes** (sello + índice) salen del **gestor de secretos**, no del artefacto ni del repo.
- [ ] Las credenciales de BD las entrega `go-gobierno` (`credenciales()`) y la aplicación **no tiene permisos** sobre `database/creds` en OpenBao ([cómo](../../../modules/go-gobierno/README.md#quién-entrega-las-credenciales-de-bd)). Un token fijo no arranca en producción.
- [ ] OpenBao está instalado [como en producción](../../../modules/go-gobierno/openbao/produccion/README.md): tres nodos que votan, raíz sin red y token raíz anulado.
- [ ] Quien administra OpenBao **no** aprueba accesos.
- [ ] Las **claves antiguas** de cada base están [retiradas](../../../modules/go-gobierno/README.md#retirar-las-claves-antiguas), después de observar un ciclo completo.
- [ ] La BD destino usa **TLS** (no `sslmode=disable`) y el rol de grupo tiene **el mínimo privilegio**.
- [ ] La aplicación tiene **identidad propia y concesión aprobada** en [go-gobierno](../../../modules/go-gobierno/README.md), y el cliente se construye con `gobierno(...)`. Reemplaza al `RepositorioPolitica` del §8.
- [ ] La app **no** tiene ninguna cadena de conexión con usuario/clave (regla **CIC-01**).

**Corrección del broker:**
- [ ] `PropagadorIdentidad` correcto para tu motor y **RLS activa** si dependes de aislamiento por fila.
- [ ] `getConnection` siempre en **try-with-resources** (dispara la limpieza de la sesión y la devolución al pool).
- [ ] Kill switch probado: revocar propaga en **< 5 s** (GO-18).
- [ ] TTL de la concesión ≤ TTL de la credencial dinámica de OpenBao.

**Gobierno:**
- [ ] El pase a producción lo **certifica un humano** que **no** fue el autor (`AI-02` + `SOD-01`).
- [ ] Rotación de llaves GO-SYM-1 planificada (crypto-agilidad: [ADR-017](../adr/ADR-017-cripto-agilidad-pqc.md)).

---

## 14. Migración desde el método actual (AS-IS)

El punto de partida (credenciales estáticas en la app, un usuario de BD compartido) está en `../../01-AS-IS-metodo-autenticacion-go.md`; el destino en `../../02-TO-BE-metodo-go-v2.md`. Ruta incremental sugerida:

1. **Sombra:** cablea GO en un endpoint de solo-lectura; compara resultados con el acceso viejo.
2. **Identidad:** activa el `PropagadorIdentidad` + RLS en una tabla; valida el aislamiento.
3. **Credenciales dinámicas:** mueve ese rol a OpenBao; elimina la credencial estática de ese flujo.
4. **Corta el acceso directo:** revoca el usuario compartido para ese flujo; el cupo y el kill switch quedan activos.
5. Repite por rol/flujo hasta retirar el usuario compartido por completo.

---

## 15. Alcance honesto: qué NO cubre esta versión (G1)

Para no sorprender a nadie en la integración:

- **`getConnection()` ambiental** (concesión tomada del contexto de la petición, sin pasarla explícita — D3): es un refinamiento posterior; hoy la concesión se pasa **explícita**.
- **Oracle:** el **núcleo Oracle ya está cerrado y probado** (4.º motor por los mismos puertos; E2E de identidad verde contra Oracle 19c real, identidad por *client identifier* leída con `SYS_CONTEXT`, credenciales dinámicas validadas, DRCP validado). Lo que queda son **residuales fuera del núcleo**: plugin `oracle-database-plugin` externo de OpenBao (prerrequisito de ops · requiere Oracle Instant Client), TLS por wallet y Unified Auditing (config-as-code del DBA), y el proxy TNS **deferido por decisión**; el cierre formal es un acto humano (spike **H11** + revisión legal). Ref.: `../g1/cierre-oracle.md` · [ADR-014](../adr/ADR-014-estrategia-oracle.md).
- **Tope de la cadena de auditoría:** en el esqueleto se mantiene en memoria; en producción proviene del **almacén append-only** (lo cablea tu `PublicadorAuditoria`).
- **Producción:** construir el cliente con `construirParaProduccion()`, que no arranca si falta un control. Tras una `ResultadoInciertoException`, **consultar si la operación quedó hecha antes de repetirla** (detalle).
- **Cupo de réplicas caídas:** por defecto sus permisos vencen a los 15 s, aunque alguna conexión pueda seguir abierta en la BD. Para retenerlos hasta comprobar el cierre hay que [activarlo y programar el conciliador](../g1/paridad-sdk.md#réplica-que-deja-de-responder). El [límite por servidor](../g1/paridad-sdk.md#límite-por-servidor) también es opcional.
- **G2 (sidecar) / G3 (gateway):** mismo patrón de uso desde la app; el plano de control se externaliza. Ver `../tempo-entrega.md`.

---

## 16. Para ir más a fondo

- Arquitectura y reglas de capas: `guia-ti.md` · [ADR-001](../adr/ADR-001-estilo-arquitectonico-mpc-limpio.md)
- Contratos (los 8 puertos) y diseño: [`../diseno/D3-contratos.md`](../diseno/D3-contratos.md)
- Criptografía GO-SYM-1: [ADR-015](../adr/ADR-015-go-crypto-perfil-simetrico.md)
- Rendimiento y caos (evidencia): [`../g1/rendimiento-g4.md`](../g1/rendimiento-g4.md) · Conformidad: `../g1/conformidad-go13.md`
- Estado vivo: `../estado-arquitectura-y-producto.md`
- Laboratorio reproducible: `labs/spk-02-openbao-pg/README.md`

---
*Guía de implementación de SGA2 (grado G1 · SDK). Código y firmas tomados de `modules/`. Asistido por IA (A3); la certificación de un despliegue es acto humano (AI-02).*
