# go-gobierno: qué aplicación puede usar qué base

Servicio del plano de control que responde a una pregunta: **¿esta aplicación tiene una concesión aprobada para esta base?** El SDK, en Java y .NET, la hace antes de abrir cada sesión y la repite cada 5 s. Cierra el hallazgo P0-03; las decisiones están en [ADR-021](../../docs/gobierno/adr/ADR-021-gobierno-de-accesos.md).

Es un proceso aparte, escrito en Java. Las aplicaciones no llevan este código ni acceden a sus tablas.

## Cómo decide

```mermaid
sequenceDiagram
    participant A as Aplicación con el SDK
    participant G as go-gobierno
    participant P as PostgreSQL central
    participant B as Base de la empresa
    A->>G: mTLS: ¿puedo usar norte / operaciones / read-write?
    Note over G: La identidad sale del certificado,<br/>no de lo que dice el mensaje
    G->>P: identidad, concesión, destino y política
    alt todo activo, vigente y aprobado
        G-->>A: base, operaciones y vigencia (60 s)
        A->>B: abre la sesión con el usuario final
    else falta algo
        G-->>A: no (el motivo queda solo en la auditoría)
    end
    loop cada 5 s
        A->>G: ¿sigue vigente?
        Note over A: si no, corta la sesión
    end
```

Por defecto la respuesta es no. Deben cumplirse a la vez:

- identidad, componente, aplicación, servicio, empresa, base y pool **activos**;
- concesión **aprobada por otra persona** y dentro de sus fechas;
- identidad registrada **antes** de esa aprobación, y base de destino igual a la que se aprobó;
- política **aprobada**. Las operaciones son las que estaban en la política al aprobar la concesión **y** siguen en la actual: recortar rige en segundos; ampliar exige aprobar la concesión de nuevo.

Si el servicio no responde, lo ya autorizado sirve hasta vencer (60 s por defecto) y no se extiende.

## PostgreSQL y YAML

El modelo y el YAML dicen lo mismo: cada tabla usa **nombres, no números internos**, y sus columnas se llaman como los campos del YAML. Por eso lo exportado de una instalación se importa en otra.

| `kind` | Tabla |
| --- | --- |
| `Organization` · `Environment` | `go_registry.organization` · `environment` |
| `Tenant` | `go_empresa` + `go_registry.tenant` |
| `DatabaseServer` · `DataSource` · `ConnectionPool` | `go_servidor` · `go_fuente` · `go_definicion_pool` (las que ya usaba el SDK) |
| `Application` · `Workload` | `go_registry.application` · `workload` + `workload_identity` |
| `DatabaseService` · `ServiceBinding` | `go_catalog.database_service` · `service_binding` |
| `AccessProfile` · `RolePolicy` | `go_security.access_profile` · `role_policy` + `policy_version` |
| `ServiceGrant` | `go_governance.service_grant` + `grant_approval` |

| Operación | Qué hace |
| --- | --- |
| **Importar** | Todo o nada. Repetirlo no cambia nada. Rechaza campos desconocidos, claves repetidas y referencias inexistentes. Con `dryRun=true` solo informa |
| **Exportar** | Siempre el mismo texto para el mismo contenido, así que se puede comparar en git. **Sin secretos:** solo la ruta en OpenBao |
| **Restaurar** | Repone también aprobaciones e historial. Solo por consola y en una base vacía |

- **Un YAML no puede aprobarse a sí mismo.** `spec` es lo que se pide y `status` lo que registró el servicio; al importar, `status` se ignora. Las políticas entran como borrador y las concesiones como solicitud.
- **Importar no borra** lo que falta en el archivo. Para apagar algo se pone `active: false`. Excepción: si un `Workload` trae la lista `identities`, las que no estén en ella se desactivan.
- **La auditoría no se exporta.** Se respalda con PostgreSQL.

Ejemplos: [tiendapay.yaml](ejemplos/tiendapay.yaml) · [reportes.yaml](ejemplos/reportes.yaml).

## Ponerlo en marcha

```bash
psql "$BD" -f modules/go-adapters/sql/definiciones-pool.sql   # si aún no existe
psql "$BD" -f modules/go-gobierno/sql/gobierno.sql
psql "$BD" -c "CREATE ROLE go_gobierno LOGIN PASSWORD '...'"
psql "$BD" -f modules/go-gobierno/sql/permisos.sql
cd modules/go-gobierno/java && mvn package
java -jar target/go-gobierno-0.1.0.jar servir      # o: exportar · restaurar archivo.yaml
```

| Variable `GO_GOBIERNO_…` | Qué es |
| --- | --- |
| `BD` · `BD_USUARIO` · `BD_CLAVE_ARCHIVO` | URL JDBC, usuario y **archivo** con la clave |
| `CERTIFICADO` · `CLAVE` · `CONFIANZA` | PEM del servidor y CA de las aplicaciones. Se releen al cambiar, sin reiniciar |
| `IDP_CLAVES` · `IDP_EMISOR` · `IDP_AUDIENCIA` | Dónde verificar el token de las personas |
| `PUERTO_APLICACIONES` · `PUERTO_PERSONAS` | 8443 (exige certificado) · 8444 (exige token) |
| `VIGENCIA_SEGUNDOS` | 60. Cuánto puede seguir una aplicación sin este servicio |

## Certificados con OpenBao

Los certificados los emite el motor PKI de OpenBao. El mismo certificado abre `go-gobierno` y OpenBao, así que **la aplicación no guarda ningún token ni clave fija**, y OpenBao solo le entrega sus propias credenciales de base.

```text
CA raíz ── CA intermedia prod ──┬─ go-gobierno
        │                       ├─ tiendapay/pagos-api     → solo database/creds/norte-operaciones-rw
        │                       └─ tiendapay/reportes-api  → solo database/creds/norte-reportes-ro
        └─ CA intermedia qa ──── …
```

Con la orden `bao` ya autenticada como administrador ([pki.sh](openbao/pki.sh)):

```bash
sh pki.sh laboratorio prod                                            # solo pruebas; en producción: csr e instalar
sh pki.sh gobierno prod go-gobierno norte-operaciones-rw              # el servicio, y las credenciales de BD que entrega
sh pki.sh componente prod tiendapay pagos-api                          # la aplicación, sin permisos sobre credenciales
sh pki.sh primer-secreto prod tiendapay pagos-api                      # un solo uso, 10 min: lo canjea el despliegue
sh pki.sh baja prod tiendapay pagos-api                                # nada más, y se borran sus usuarios de BD
```

Después, [OpenBao Agent](openbao/agente.hcl) renueva el certificado con el que ya tiene y la aplicación relee los archivos.

**Producción:** clúster de tres nodos, raíz fuera de línea y administradores separados, en [openbao/produccion](openbao/produccion/README.md).

### Quién entrega las credenciales de BD

| | Las entrega `go-gobierno` (**recomendado**) | Las pide la aplicación a OpenBao |
| --- | --- | --- |
| Permisos de la aplicación en OpenBao | solo renovar su certificado | leer sus roles de `database/creds` |
| Sin concesión vigente | no hay credencial | la obtiene igual |
| Al quitar la concesión | el usuario de BD se borra en 0,3 a 0,6 s, **aunque no use el SDK** | solo la corta el SDK |
| `connectionLimit` de la base | lo cuenta el servicio, entre todas las aplicaciones | solo lo aplica el SDK |
| Si `go-gobierno` no responde | no se abren conexiones nuevas | se abren si la autorización sigue vigente |

```java
var credenciales = gobierno.credenciales();      // el ClienteGobiernoHttp de siempre
var fuente = new FuenteDatosMultiTenantHikari(definiciones, credenciales, propagador, 10, ModoTransporte.TLS, material,
        OpcionesRotacion.porDefecto(registro, credenciales, replica), cupo);   // el mismo objeto: así se devuelven al cerrar
```

El servicio lo activa `GO_GOBIERNO_OPENBAO` (nodos separados por comas), con `GO_GOBIERNO_OPENBAO_ROL` y `GO_GOBIERNO_OPENBAO_CONFIANZA`. El rol de BD en OpenBao debe crear usuarios de una sola conexión y cortar sus sesiones al borrarlos; en PostgreSQL:

```sql
-- creation_statements
CREATE ROLE "{{name}}" LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}' CONNECTION LIMIT 1;
-- revocation_statements: sin esto, borrar el usuario no cierra lo que tenga abierto
ALTER ROLE "{{name}}" NOLOGIN;
SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = '{{name}}';
DROP ROLE IF EXISTS "{{name}}";
```

Para la otra opción se agregan los roles de BD al final de `pki.sh componente …` y se usa:

```java
var openbao = new SesionOpenBao(URI.create("https://openbao:8200"), identidadOpenBao, "prod.tiendapay.pagos-api", Duration.ofSeconds(5));
var credenciales = new ProveedorCredencialOpenBao(openbao);   // y new RevocadorCredencialOpenBao(openbao), para la rotación
```

- **`SesionOpenBao` acepta la lista de nodos:** si uno no responde o está sellado, sigue con el siguiente.
- **`CONFIANZA` de `go-gobierno` = la intermedia de su entorno,** no la raíz. Con la raíz, quien administre la CA de QA podría fabricar identidades de producción.
- **El token de OpenBao debe durar al menos el doble que la credencial de BD** (2 h y 1 h, por ejemplo). Al vencer un token, OpenBao borra los usuarios que creó; el SDK cambia de token a la mitad y nunca declara una credencial más larga que él.
- **Si el agente está detenido más de lo que dura el certificado** (1 h), hay que emitir otro primer secreto.
- **Dar de baja a una aplicación son dos pasos:** `pki.sh baja` y apagarla en `go-gobierno`. Ninguno consulta listas de certificados revocados.
- **Quien administra OpenBao no aprueba accesos.** El servicio rechaza una aprobación si el token de la persona trae un rol `openbao-admin…`.

## Retirar las claves antiguas

Una cuenta de BD creada antes de GO sigue entrando sin pasar por él. El mismo jar las encuentra y las retira en PostgreSQL, MySQL, SQL Server y Oracle:

```bash
export GO_GOBIERNO_CUENTAS_BD=jdbc:postgresql://db-prod:5432/operaciones GO_GOBIERNO_CUENTAS_USUARIO=dba \
       GO_GOBIERNO_CUENTAS_CLAVE_ARCHIVO=/run/dba GO_GOBIERNO_CUENTAS_CONSERVAR=openbao,respaldo,replica
java -jar go-gobierno-0.1.0.jar cuentas                                            # origen, estado, sesiones, nombre y programas
java -jar go-gobierno-0.1.0.jar cuentas-retirar app_vieja "pagos-api ya usa GO"    # bloquea y corta sus sesiones
java -jar go-gobierno-0.1.0.jar cuentas-reactivar app_vieja "faltaba un proceso nocturno"
```

- **No borra nada** y se puede deshacer. No toca las que emite OpenBao, las del motor ni las indicadas en `CONSERVAR`. Exige motivo y queda en la auditoría.
- **"0 sesiones" es solo ahora.** Un proceso mensual no aparece: hay que mirar durante un ciclo completo antes de retirar.
- Reconoce las de OpenBao por su nombre (`v-…`). En SQL Server revisa solo cuentas con clave, no las de Windows.
- Para MySQL, SQL Server u Oracle hay que agregar su driver: `java -cp "go-gobierno-0.1.0.jar:driver.jar" com.jofrantoba.go.gobierno.Principal cuentas`.

## API de personas

Token del IdP en `Authorization: Bearer`. El claim de empresa limita lo que cada quien ve y decide; `*` abarca todas.

| Pedido | Rol |
| --- | --- |
| `POST /v1/import[?dryRun=true]` | `go-admin` |
| `GET /v1/export` | `go-admin` o `go-auditor`, con empresa `*` |
| `POST /v1/grants` (YAML `ServiceGrantRequest`) | `go-solicitante` |
| `GET /v1/grants[?state=requested]` | cualquiera de los cuatro, solo su empresa |
| `POST /v1/grants/{nombre}/{approve\|reject\|suspend\|reactivate\|revoke}` | `go-aprobador`; `go-admin` solo suspende y revoca |
| `POST /v1/policies/{servicio}/{perfil}/{versión}/approve` | `go-aprobador`, con empresa `*` |

Las decisiones llevan `{"reason": "..."}`. **Nadie aprueba lo que pidió, ni una política que escribió, ni una concesión para una identidad que registró.** Las dos primeras también las impide la base.

## En la aplicación

```java
var gobierno = new ClienteGobiernoHttp(URI.create("https://go-gobierno:8443"),
        new MaterialMtls(Path.of("svid.pem"), Path.of("svid_key.pem"), Path.of("bundle.pem")));
ClienteGo go = ClienteGo.builder().gobierno(gobierno) /* … lo demás, sin autorizador */ .construirParaProduccion();

go.enTransaccionConToken(token, "operaciones", "read-write", ttl, (s, cx) -> …);  // servicio, no base
go.enTransaccionMaquina("norte", "operaciones", "read-write", ttl, (s, cx) -> …, PoliticaReintento.porDefecto()); // por lotes
```

En .NET los nombres son los mismos con mayúscula inicial. Detalles a tener en cuenta:

- Se indica el **servicio**; el plano de control dice qué base lo atiende en ese entorno.
- En el token del usuario, el rol se llama `servicio:perfil` (`operaciones:read-write`).
- Un proceso sin usuario final necesita una concesión con `accessMode: machine`. En la base figura como `workload:tiendapay/conciliacion`.

## Límites

- **Una clave antigua entra sin GO hasta que se retira.** La herramienta la muestra; decidir y retirarla es de una persona.
- **Una aplicación con concesión vigente puede usar su credencial sin el SDK,** es decir, sin declarar el usuario final ni respetar las operaciones permitidas. Con `go-gobierno` como emisor queda limitada: una conexión por credencial, contada, auditada y cortada al quitar la concesión. Impedirlo del todo exige que la conexión no llegue a la aplicación: un intermediario aparte.
- **Quien administra los certificados en OpenBao puede fabricarse una identidad.** Se le separa de quien aprueba y queda registrado, pero no se le impide ([detalle](openbao/produccion/README.md#a-tener-en-cuenta)).
- **La revocación tarda** hasta 5 s; sin conexión con el servicio, hasta 60 s. Una sentencia que ya corre en el servidor puede terminar.
- **Quien tenga la clave privada de una aplicación es esa aplicación.** Debe poder leerla solo su proceso.
- **El clúster de OpenBao se probó en un solo equipo,** no en tres máquinas. **SPIRE no se probó.** No hay identidad por OAuth ni JWT.
- La aplicación comprueba al servicio por su CA y su nombre DNS, no por su identidad SPIFFE.
- La auditoría del servicio solo admite agregar, pero no está encadenada: un superusuario de PostgreSQL puede quitar los triggers.
- Una sola instancia probada. No guarda estado propio, así que deberían poder correr varias; no se midió.
- Sin consola, sin límites de cupo ni órdenes sobre los pools: eso sigue en P0-06.

## Pruebas

`mvn verify` en `java/`, con Docker: `YamlTest` (ida y vuelta, rechazos, aprobaciones), `GobiernoE2ETest` (PostgreSQL, mTLS y SDK reales), `OpenBaoPkiE2ETest` (de la CA raíz a la sesión, y credenciales entregadas por el servicio), `OpenBaoProduccionE2ETest` (clúster de tres nodos) y `CuentasE2ETest` (cuentas antiguas en los cuatro motores). Desde .NET, `GobiernoE2E` en `go-sdk/tests-e2e` usa este servicio como proceso aparte: requiere `mvn package` antes.
