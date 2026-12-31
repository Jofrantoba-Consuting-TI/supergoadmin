# G1 · Identidad verificada y pools definidos de forma central

Estado al 2026-12-30. Igual en Java y .NET.

## Qué resuelve

- **Quién entra:** la aplicación presenta el token del IdP y un rol. Empresa y usuario salen del token **ya verificado**, no de lo que diga la aplicación.
- **Qué pool usa:** un administrador lo define en el PostgreSQL central: motor, base, tamaño y límite. Si la empresa tiene varias bases, la aplicación indica cuál ([varias bases](#varias-bases-por-empresa)). El primer usuario de (empresa, fuente, rol) crea el pool en cada réplica y los demás lo comparten.
- **Qué aplicación entra:** no se trata aquí. Lo decide [go-gobierno](../../../modules/go-gobierno/README.md), que además permite cargar estas definiciones en YAML.

```mermaid
sequenceDiagram
    actor U as Usuario
    participant I as IdP
    participant A as Aplicación + SDK GO
    participant P as PostgreSQL central
    participant B as OpenBao
    participant D as BD de la empresa
    U->>I: Inicia sesión
    I-->>A: Token: usuario, empresa, roles
    A->>A: Verifica firma, emisor, audiencia, vencimiento, rol y revocación
    opt Primera vez de (empresa, fuente, rol) en la réplica
        A->>P: Definición del pool (con caché en Valkey)
        A->>B: Credencial temporal
        A->>D: Abre la conexión, dentro del límite de esa base
    end
    A->>D: Aplica la identidad del usuario y ejecuta
```

## Uso en Java

```java
var definiciones = new RepositorioDefinicionPoolValkey(
        new RepositorioDefinicionPoolJdbc(central), jedis, kSeal, "go:");
var cupo = OpcionesCupo.porDefecto(
        new ControlCuposValkey(jedis, new LimitesDefinidos(definiciones), "go:"));
var fuente = new FuenteDatosMultiTenantHikari(definiciones, openBao, propagador, 10,
        ModoTransporte.TLS, materialBd, rotacion, cupo); // el 10 no se usa: manda la definición

var go = ClienteGo.builder().concesiones(concesiones).fuente(fuente)
        .verificador(new VerificadorIdentidadJwt(
                URI.create("https://idp.ejemplo/realms/go/protocol/openid-connect/certs"),
                "https://idp.ejemplo/realms/go", "mi-app", ClaimsIdentidad.keycloak(), ModoTransporte.TLS))
        .construir(); // laboratorio; en producción, construirParaProduccion() exige además los controles que faltan aquí

try (SesionGo s = go.abrirSesionConToken(tokenDelUsuario, "lectura", Duration.ofMinutes(15))) {
    // s.conexion()
}
```

## Varias bases por empresa

Una **fuente** es el nombre lógico de una base de la empresa. Cada pool se identifica por **empresa + fuente + rol**, y un solo cliente GO atiende todas, aunque sean de motores distintos.

```java
var fuente = new FuenteDatosMultiTenantHikari(definiciones, openBao, new PropagadorIdentidadMultimotor(), 10,
        d -> d.fuente().equals("rrhh") ? new TransporteBd(ModoTransporte.TLS, tlsMysql)
                                       : new TransporteBd(ModoTransporte.TLS, tlsPostgres),
        rotacion, cupo);

go.abrirSesionConToken(token, "ventas", "lectura", ttl); // PostgreSQL
go.abrirSesionConToken(token, "rrhh", "lectura", ttl);   // MySQL; el token debe traer el rol rrhh:lectura
```

| Aspecto | Por fuente |
| --- | --- |
| **Permiso** | El token debe traer `fuente:rol`, por ejemplo `rrhh:lectura`. Tener `lectura` no da acceso a RR. HH. La política de operaciones usa el mismo nombre |
| **Límite de conexiones** | Cada base tiene el suyo: agotar una no quita lugares a otra |
| **Rotación** | `rotacion.enFuente("rrhh").rotar(empresa, rol)`; `programar(empresa, "rrhh", rol, periodo)` |
| **Apagado** | `go_fuente.activa = false` cierra solo esa base; `go_empresa.activa = false`, todas |
| **TLS** | Se elige para cada base |
| **Una base que no responde** | Las demás siguen atendiendo y recibiendo cambios |

- Quien no indica fuente usa `principal`: el código anterior no cambia, ni sus claves en Valkey.
- El nombre admite minúsculas, números, `-` y `_`. El rol no puede llevar `:`.
- **Una transacción abarca una sola base.** Para operaciones entre dos, usar eventos con compensación (saga).
- Una réplica de lectura es otra fuente, por ejemplo `ventas-replica`.
- **No hay tope por empresa que sume todas sus bases.** Una petición que ya tiene una conexión y espera otra podría bloquear a las demás. Si dos fuentes están en el mismo servidor, sus límites se suman: hay que repartirlos o poner un [límite por servidor](paridad-sdk.md#límite-por-servidor).

## Notas para .NET

En .NET los nombres son los mismos, salvo `RepositorioDefinicionPoolAdo` (recibe una función que abre la conexión central) y `new LimitesDefinidos(definiciones).De`. El transporte por base se pasa a `BordeBd.Abridor(crear, d => new TransporteBd(…))`, y `crear` elige el driver según el motor.

## Preparación

1. Crear las tablas con [`definiciones-pool.sql`](../../../modules/go-adapters/sql/definiciones-pool.sql). Las aplicaciones solo necesitan `SELECT`.
2. En Keycloak, agregar al cliente dos *mappers* del token de acceso: el atributo `tenant` del usuario, que solo debe poder editar un administrador, y la **audiencia** de la aplicación.
3. Definir empresas (`go_empresa`), bases (`go_fuente`), pools (`go_definicion_pool`) y, si se usa, el límite de cada servidor (`go_servidor`) con SQL. Fuera de la fuente `principal`, crear en Keycloak los roles `fuente:rol`. Todavía **no hay API ni consola** de administración.

## Reglas

| Situación | Qué pasa |
| --- | --- |
| Token con firma, emisor, audiencia o vencimiento incorrectos, o sin empresa | Se rechaza |
| El usuario no tiene el rol, o fue revocado después de emitirse el token | Se deniega y queda en la auditoría |
| Verificador configurado y la aplicación pasa la empresa como texto | Error: esos métodos quedan deshabilitados |
| La sesión pide más tiempo que el que le queda al token | La concesión dura lo que el token |
| Cambia el tamaño o el límite | Se aplica sin reiniciar |
| Cambia la base, el servidor o el secreto | Pool nuevo; lo que está en curso termina en el anterior, que luego se cierra |
| Se desactiva el pool, la fuente o la empresa | No se presta más; lo que está en curso termina y se cierra todo |
| PostgreSQL central caído | Los pools ya creados siguen; los que falten no se crean |
| Valkey caído | Las definiciones se leen de PostgreSQL. Con cupo, no se abren conexiones nuevas |

Los cambios se ven en unos **10 s** como máximo: 5 s de caché y 5 s entre lecturas. Las definiciones en caché van selladas y ligadas a su clave: quien escriba en Valkey no puede desviar un pool a otro servidor.

## Límites conocidos

- Revocar a alguien en GO no cierra su sesión en el IdP: si renueva el token, vuelve a entrar. Hay que **deshabilitarlo también en el IdP**.
- Desactivar una empresa no corta lo que está en curso: espera a que termine. Para ponerle un tope hay que configurar la rotación con límite de drenaje, que también se aplica aquí.
- Un usuario pertenece a **una** empresa por token. Si el claim trae una lista, se rechaza.
- El rol del IdP y el del pool deben llamarse igual (`fuente:rol` fuera de la principal).
- Sin `verificador`, el SDK sigue aceptando la empresa como texto, por compatibilidad.

## Evidencia

- Pruebas permanentes: `VerificadorIdentidadJwtTest`, `SesionConTokenTest`, `DefinicionCentralTest`, `MultiplesBasesTest`, `FuentesTest` y `FormatoDefinicionTest` en Java; `IdentidadTests`, `SesionConTokenTests`, `DefinicionE2E`, `MultiplesBasesE2E`, `FuentesTests` y `DefinicionTests` en .NET. La caché de definiciones tiene el mismo formato byte a byte en ambos.
- Con PostgreSQL y MySQL en la misma aplicación y **MySQL congelado** mientras cuatro hilos insistían con él: PostgreSQL siguió sin errores, con una espera máxima de 6 ms en Java y 24 ms en .NET, y aplicó un cambio de base.
- SQL Server y Oracle se prueban con el mismo propagador de varios motores, pero cada uno en su propia corrida: los cuatro a la vez no se han probado.
- A mano, contra un **Keycloak real**: ambos lenguajes aceptan el token de un usuario con empresa y rechazan el de uno sin empresa, uno alterado y el de otra audiencia.
