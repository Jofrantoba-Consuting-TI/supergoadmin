# G1 · Paridad del SDK Java ≡ .NET

Estado al 2026-12-31. Java es la referencia; lo que se exige igual es el **comportamiento y el formato** de lo que viaja, no la implementación.

## Tabla de equivalencias

| Capacidad | Java | .NET |
| --- | --- | --- |
| Fachada, sesión y reintentos | `ClienteGo` · `SesionGo` · `PoliticaReintento` | los mismos nombres |
| Modo producción, corte de sesiones y COMMIT dudoso (detalle) | `construirParaProduccion` · `vigilarSesiones` · `ResultadoInciertoException` | `ConstruirParaProduccion` · `VigilarSesiones` · `ResultadoInciertoException` |
| Aplicación verificada y concesión aprobada ([detalle](../../../modules/go-gobierno/README.md)) | `ClienteGobiernoHttp` · `gobierno` · `abrirSesionMaquina` | `ClienteGobiernoHttp` · `Gobierno` · `AbrirSesionMaquina`; **mismo servicio** |
| Entrada a OpenBao con el certificado de la aplicación ([detalle](../../../modules/go-gobierno/README.md#certificados-con-openbao)) | `SesionOpenBao` | `SesionOpenBao` |
| Credenciales entregadas por el plano de control | `ClienteGobiernoHttp.credenciales()` | `ClienteGobiernoHttp.Credenciales()` |
| Concesiones y revocación en Valkey | `RegistroConcesionValkey` · `ListaRevocacionValkey` | los mismos nombres |
| Pool por (empresa, fuente, rol) | `FuenteDatosMultiTenantHikari` | `FuenteDatosMultiTenantPool` |
| Varias bases y motores por empresa ([detalle](identidad-y-pools-centrales.md#varias-bases-por-empresa)) | `Fuentes` · `PropagadorIdentidadMultimotor` · `TransporteBd` | los mismos nombres |
| Rotación sin conexiones huérfanas | `OpcionesRotacion` · `RegistroGeneracionValkey` | los mismos nombres |
| Sesión limpia al devolver la conexión ([detalle](#limpieza-de-la-sesión-al-devolver-la-conexión)) | `PropagadorIdentidad.revertir` | `IPropagadorIdentidad.Revertir` |
| Cupo por empresa en todo el clúster | `OpcionesCupo` · `ControlCuposValkey` | los mismos nombres; **mismo contador** |
| Token del IdP verificado | `VerificadorIdentidadJwt` (Nimbus) | `VerificadorIdentidadJwt` (Microsoft.IdentityModel) |
| Pools y límites definidos de forma central ([detalle](identidad-y-pools-centrales.md)) | `RepositorioDefinicionPoolJdbc` · `RepositorioDefinicionPoolValkey` · `LimitesDefinidos` | `RepositorioDefinicionPoolAdo` · `RepositorioDefinicionPoolValkey` · `LimitesDefinidos`; **misma caché** |
| Caché local de concesiones | `RegistroConcesionCache` (Caffeine) | `RegistroConcesionCache` (`MemoryCache`) |
| Transporte TLS o en claro por canal | `PoliticaTransporte` · `BordeBd` · `BordeValkey` · `BordeOpenBao` | los mismos nombres |
| Telemetría OpenTelemetry (logs) | `PublicadorTelemetriaOtel` · `ClienteGo…telemetria` · decoradores ([detalle](../../../modules/go-observabilidad/README.md)) | los mismos nombres |
| Criptografía simétrica | `GoSym1` | `GoSym1` |
| Firma y KEM poscuánticos | `GoPqc` (BouncyCastle) | `GoPqc` (nativo de .NET 10) |

## Diferencias que quedan, y por qué

| Tema | Java | .NET |
| --- | --- | --- |
| Driver de BD | el pool arma la URL y usa JDBC | la aplicación entrega la fábrica de conexiones a `BordeBd.Abridor`; el módulo no depende de ningún driver |
| CA para MySQL | truststore PKCS12 | archivo PEM |
| CA para SQL Server | truststore PKCS12 | almacén de confianza del sistema, o el certificado exacto del servidor: el driver no acepta una CA suelta |
| CA para Valkey y OpenBao | `SSLContext` | `X509Certificate2Collection` |
| Con el servidor Valkey no confiable | falla la primera operación | falla al crear la conexión |

## Cómo usar el transporte en .NET

```csharp
var pol = PoliticaTransporte.Segura().SinTlsBd(); // la BD de esta empresa aún no tiene TLS
var abridor = BordeBd.Abridor((motor, cadena) => new NpgsqlConnection(cadena), pol.Bd, null);
var fuente = new FuenteDatosMultiTenantPool(descriptores, proveedor, propagador, 10, abridor,
    rotacion: null, cupo: OpcionesCupo.PorDefecto(new ControlCuposValkey(db, 200, "go:")));
```

## Defectos encontrados al igualar

1. **Pool .NET lleno esperaba sin límite.** Ahora falla a los 30 s, como Java. También se agregaron `Reciclar` y la vida máxima de 30 min.
2. **Identidad en MySQL desde .NET.** MySqlConnector rechaza las variables `@go_*` si la cadena no lleva `Allow User Variables=True`; `BordeBd` lo incluye. Quien arme su propia cadena debe ponerlo.
3. **Caché Java.** Un token revocado mientras otra petición lo leía podía quedar en caché hasta vencer. La carga ahora es atómica por token; .NET nace con la misma garantía.

4. **El cupo no protegía la BD al autoescalar.** Contaba conexiones prestadas; las ociosas de cada pool no se contaban. Con límite 8 se midieron 30 abiertas. Además, una réplica caída dejaba el cupo ocupado para siempre. Rediseñado: ver la sección siguiente.
5. **Cerrar una conexión MySQL con la BD congelada esperaba sin límite en .NET.** MySqlConnector se despide del servidor y aguarda. El pool espera 5 s como máximo; el permiso del cupo se suelta cuando la conexión cierra de verdad.
6. **Java: `NullPointerException` al devolver una conexión cedida a otro pool** si la aplicación le había cambiado algún ajuste. HikariCP no admite cerrar una conexión que ya expulsó.

## Cupo por empresa: cómo protege la BD

El límite es de conexiones **abiertas** en cada base, sumando todas las réplicas y todos los servicios que usan el mismo tenant, en Java o .NET.

1. **Un permiso por conexión física**, desde antes de abrirla hasta después de cerrarla. Una ociosa también lo ocupa.
2. **Los permisos vencen** a los 15 s (configurable) si la réplica no los renueva: los de una réplica caída se liberan solos. Si sus sesiones siguen abiertas en la BD, el total puede pasar del límite; para evitarlo, [retener hasta comprobar el cierre](#réplica-que-deja-de-responder).
3. **Las conexiones se reparten.** Si un pool espera lugar, los demás cierran sus ociosas; quien tenga dos o más que él cierra alguna al devolverse. Con más pools que cupo se turnan: cada uno conserva su última conexión al menos 1 s.
4. **Espera configurable** (5 s por defecto) antes de fallar con `CupoAgotadoException`.

Medido en PostgreSQL (`pg_stat_activity`, muestreo cada ~5 ms), pools de 10, 10 hilos por réplica, el 2026-12-30:

| Escenario | Límite | Máximo abiertas | Peticiones rechazadas |
| --- | --- | --- | --- |
| Java y .NET, de 2 a 4 réplicas, sin cupo | — | 40 | 0 |
| Dos servicios (Java y .NET), de 2 a 4 réplicas | 8 | **8** | 0 |
| Mismo servicio Java, de 2 a 4 réplicas | 8 | **8** | 0 |
| Mismo servicio .NET, de 2 a 4 réplicas | 8 | **8** | 0 |
| 3 réplicas y una muere (`kill`) | 8 | **8** | 0; su cupo se recuperó en menos de 16 s |
| 5 réplicas para 3 lugares | 3 | **3** | 10 de unas 4 900; las 5 atendieron |

**Los otros tres motores**, con las mismas réplicas y los mismos límites, contando las sesiones en cada servidor (2026-12-30):

| Máximo de conexiones abiertas | Límite | MySQL 8.0 | SQL Server 2022 | Oracle XE 21c | Oracle 19c (19.9) |
| --- | --- | --- | --- | --- | --- |
| Java y .NET, de 2 a 4 réplicas, sin cupo | — | 38 | 39 | 40 | 39 |
| Dos servicios (Java y .NET), de 2 a 4 réplicas | 8 | 8 | 8 | 8 | 8 |
| Mismo servicio Java, de 2 a 4 réplicas | 8 | 8 | 8 | 8 | 8 |
| Mismo servicio .NET, de 2 a 4 réplicas | 8 | 8 | 8 | 8 | **9** con el driver 23.6.1; 8 en 6 corridas con el 23.26.401 |
| 3 réplicas y una muere (`kill`) | 8 | 8 | 8 | 8 en 12 de 13 corridas; **9 en una** (defecto del driver) | 8 en 5 corridas |
| 5 réplicas para 3 lugares | 3 | 3 | 3 | 3 | 3 |

**Exceso de una conexión en Oracle con .NET: defecto del driver.** `Oracle.ManagedDataAccess.Core` 23.6.1 puede fallar con `NullReferenceException` en `PoolManager.CreateNewPR` cuando un proceso recién arrancado abre varias conexiones a la vez, también con `Pooling=false`. La petición falla y la sesión ya creada queda viva en Oracle unos 1,9 s sin que nadie la controle; GO devuelve el permiso y el total supera el límite en una. Reproducido **sin GO** (procesos nuevos, 8 aperturas escalonadas, Oracle 19c):

| Variante | Arranques | Con error |
| --- | --- | --- |
| Driver 23.6.1 | 631 | 12 |
| Driver 23.6.1, con la primera apertura del proceso a solas | 280 | 0 |
| Driver 23.26.401 | 350 | 0 |
| Driver 23.6.1, un usuario distinto por conexión (como con OpenBao) | 138 | 2 |
| Lo mismo, **abriendo con el SDK corregido** | 602 | 0 |

**Corregido el 2026-12-30:** `BordeBd.Abridor` deja que la primera apertura a Oracle de cada proceso vaya sola; si la BD no responde, las demás esperan turno 5 s como máximo. Quien arme su propio abridor no tiene esa protección. Aun así, **usar el driver 23.26.401 o posterior**; las pruebas del repositorio ya lo usan.

Reglas de uso:

- **El mismo límite en todos los servicios del tenant.** Cada réplica aplica el que tiene configurado: si difieren, el mayor acapara. Con [límites definidos de forma central](identidad-y-pools-centrales.md) todos leen el mismo.
- Dejar margen bajo `max_connections` para administración, respaldos y las conexiones con que OpenBao crea usuarios: esas no pasan por el cupo.
- Dimensionar el cupo para que haya al menos una conexión por réplica: con menos funciona, pero se gasta tiempo en abrir y cerrar.
- **Cambia la forma de usarlo:** `FuenteDatosConCupo` ya no existe; el cupo se pasa al pool con `OpcionesCupo`.
- **No mezclar con la versión anterior sobre el mismo Valkey:** la clave es la misma y el formato no. Si queda una clave `…:cupo` antigua, los pedidos fallan hasta borrarla (con las réplicas viejas detenidas).

### Réplica que deja de responder

Opcional, agregado el 2026-12-31. Con `reteniendoInciertos()`, un permiso vencido **sigue ocupado** hasta que el plano de control comprueba en la BD que la sesión se cerró.

```java
// En cada aplicación
var control = new ControlCuposValkey(jedis, limites, "go:").reteniendoInciertos();
// En el plano de control, cada pocos segundos
var conciliador = new ConciliadorCupos(control, definiciones, new TerminadorSesionesJdbc(abrirComoAdministrador));
conciliador.programar(Duration.ofSeconds(5)); // o conciliar(), para una sola pasada
```

1. Antes de abrir, la réplica anota en Valkey el usuario de BD y el servidor. Si no puede, no abre.
2. Al vencer, el permiso pasa a **incierto**: cuenta y no caduca. Si la réplica reaparece, lo recupera.
3. El conciliador cuenta las sesiones de ese usuario y libera solo las que sobran. Ante una duda (BD caída, base redefinida, falta de permisos), el lugar sigue ocupado.
4. **Relevo (P0-02, agregado el 2027-01-01).** Cada sesión anotada lleva también el participante (el pool) que la abrió. Al liberar sus lugares, el conciliador **releva** (`fencer`) en el mismo paso atómico al participante que cumple las tres condiciones siguientes:
   - Se le venció un permiso y no volvió a llamar a Valkey.
   - No tiene permisos vigentes.
   - No espera lugar.

   Si ese zombi reaparece, no toma lugares, no renueva ni abre. Tampoco recupera sus permisos viejos, ni al renovar ni al declararlos dudosos. A un participante vivo no se le releva: el que renueva deja de constar como vencido, y el que quedó ocioso tras una conexión dudosa nunca venció. Una instancia nueva del mismo participante tiene una generación posterior y sigue operando. Las anotaciones de versiones anteriores, que no guardan el participante, se concilian igual y no relevan a nadie.

- **Activarlo junto con el conciliador.** Sin él, los lugares de las réplicas caídas no vuelven y el cupo se agota. Por eso no viene activado, salvo en `construirParaProduccion()`, que lo exige. Hay que ponerlo en marcha desde el plano de control.
- **Las aplicaciones no reciben permisos de administrador.** El conciliador necesita ver las sesiones ajenas: `PROCESS` en MySQL, `VIEW SERVER STATE` en SQL Server, `v$session` en Oracle.
- **Exacto con un usuario por conexión** (OpenBao). Con un usuario compartido, sus sesiones ajenas a GO, o las de otra base del mismo servidor, retienen lugares de más; nunca de menos.
- **Si la base se dio de baja o cambió de servidor**, no se puede comprobar: tras verificarlo, el operador usa `liberarSinComprobar(empresa, fuente, operador, motivo)`.
- **Actualizar todas las réplicas antes de activarlo:** las que no lo tengan liberan a ciegas.

### Límite por servidor

Opcional, agregado el 2026-12-31. Cada conexión ocupa un lugar en su base **y otro en su servidor**, donde suman todas las empresas.

```java
var cupo = OpcionesCupo.porDefecto(control).conLimitePorServidor(control);
```

- Con `LimitesDefinidos`, el tope se lee de la tabla `go_servidor`. **Un servidor que no esté en ella no recibe conexiones.**
- El servidor es el `host` tal como está escrito: un alias y la IP del mismo equipo cuentan aparte.
- El reparto es entre pools, no entre empresas: una con más pools puede ocupar más lugares, dentro del límite de sus bases.
- Hay que configurarlo en todos los servicios: el que no lo tenga abre sin contar.

Medido en PostgreSQL con tres empresas, 4 conexiones permitidas en cada base y **5 en el servidor**: máximo **5** abiertas en ambos lenguajes; las tres empresas atendieron.

## Limpieza de la sesión al devolver la conexión

Hasta el 2026-12-30 lo que un usuario dejaba en la sesión lo heredaba el siguiente: la identidad mientras la conexión estaba ociosa, y también el rol, los ajustes, los bloqueos y las tablas temporales. En .NET, además, una transacción sin terminar no se deshacía. Ahora, antes de quedar ociosa, la conexión se deja como recién abierta. **Si no se puede, se cierra** y no vuelve al pool.

| Motor | Qué se limpia | Qué queda |
| --- | --- | --- |
| PostgreSQL | todo lo de `DISCARD ALL`, menos las sentencias preparadas | nada conocido |
| MySQL | todo: reinicio de sesión del propio servidor | con un driver distinto de Connector/J o MySqlConnector, solo transacción e identidad |
| SQL Server | transacción, identidad, `EXECUTE AS`, tablas `#`, aislamiento, `LOCK_TIMEOUT`, `ROWCOUNT`, `XACT_ABORT` | bloqueos `sp_getapplock` de sesión, otras claves de `SESSION_CONTEXT`, otras opciones `SET`. El reinicio completo (`sp_reset_connection`) no se puede llamar desde un cliente |
| Oracle | transacción, identidad, aislamiento, variables de paquetes | `SET ROLE`, `CURRENT_SCHEMA`, otros `ALTER SESSION`, filas de tablas temporales de sesión |

- **Una aplicación no debe contar con ajustes que hizo en un préstamo anterior.** Los que van en la cadena de conexión se conservan.
- **Transacción abierta con texto** (`BEGIN` como SQL): se deshace. En PostgreSQL con .NET se cierra la conexión.
- **Costo**, en milisegundos por préstamo y devolución, sin limpiar → limpiando (BD local, 1000 repeticiones, una corrida):

| | PostgreSQL | MySQL | SQL Server | Oracle |
| --- | --- | --- | --- | --- |
| Java | 0,40 → 1,01 | 0,43 → 2,25 | 0,54 → 1,26 | 0,56 → 2,29 |
| .NET | 0,29 → 0,86 | 0,27 → 0,55 | 0,40 → 0,90 | 0,67 → 0,77 |

- **BD congelada:** devolver la conexión tarda 5 s en Java. En .NET, entre 5 y 10 s; en PostgreSQL llega a 20 s, porque Npgsql pide antes la cancelación por otra conexión. SQL Server y Oracle no se midieron congelados.
- Pruebas permanentes: `LimpiezaSesionTest` y `LimpiezaSesionE2E`, cuatro motores cada una.

## Límites conocidos, iguales en ambos

- **Cupo con Valkey inaccesible:** no se abren conexiones nuevas y las abiertas siguen sirviendo. Si solo una réplica pierde Valkey, sus permisos vencen aunque sus conexiones sigan abiertas, y el total puede superar el límite hasta que se reconecte, salvo que se [retengan](#réplica-que-deja-de-responder). Se prefirió no cortar el servicio.
- El escalado de 2 a 4 réplicas tiene prueba permanente en los cuatro motores y ambos lenguajes (`CupoPoolPostgresTest`, `CupoPoolMotoresTest`, `CupoE2E`, `CupoMotoresE2E`). La caída con `kill` y la mezcla de Java con .NET se midieron a mano. En Oracle con .NET, abrir con `BordeBd.Abridor` y un driver 23.26.401 o posterior (ver arriba).
- `Revocar(token)` limpia la caché de **esa** réplica; las demás la conservan hasta el máximo configurado. La revocación por usuario o empresa sí es inmediata en todas.
- TLS de Oracle: se arma la dirección TCPS, pero no se ha probado contra un Oracle con TLS.

## Evidencia

Corrida del 2026-12-31, salvo donde se indica, en el equipo de desarrollo (JDK 21, .NET 10, Docker):

| Módulo | Java | .NET |
| --- | --- | --- |
| `go-adapters` | 133/133 | 64/64 unitarias · 76/76 contra servidores reales |
| `go-crypto` (2026-12-30) | 7/7 | conformidad 17/17 |
| `go-sdk` | 43/43 | 40/40 · 12/12 contra servidores reales |
| `go-gobierno` | 26/26 | se prueba desde `go-sdk` |
| `go-control-plane` | 70/70 | 62/62 · 4/4 contra servidores reales |
| `go-observabilidad` | 8/8 en `go-adapters` · 3/3 en `go-sdk` contra un Collector y PostgreSQL reales | 8/8 · 3/3 contra un Collector y PostgreSQL reales |

- `go-adapters` se corrió por partes por la memoria del equipo; ninguna prueba quedó fuera.
- Réplica que deja de responder: `CupoPoolMotoresTest`, `CupoPoolPostgresTest` y sus pares .NET aíslan una réplica de Valkey con su conexión abierta en cada motor. En Java, además, `ConciliadorCuposTest` mata un proceso en plena consulta.
- Relevo del zombi (P0-02): `ConciliadorCuposTest` en Java y `ConciliadorE2E` en .NET comprueban lo siguiente:
  - El participante que dejó de renovar queda relevado al conciliar.
  - Los participantes vivos del mismo ámbito no.
  - Una instancia nueva sigue operando.
  - Una anotación sin participante se concilia.
- La prueba Java de carga cruzada entre bases era inestable: esperaba 500 ms por un lugar y fallaba en 8 de 16 rondas, igual antes y después de este cambio. Con los 5 s por defecto, 0 de 16.
- TLS y en claro: PostgreSQL, MySQL y SQL Server; en .NET, además, las 8 combinaciones de BD, Valkey y OpenBao, y rechazo de CA ajena y de nombre incorrecto.
- La prueba Java de cierre de sesiones en Oracle falló dos veces porque el contenedor tarda unos 58 s en arrancar y esperaba 60 s. Se amplió la espera y pasó.
