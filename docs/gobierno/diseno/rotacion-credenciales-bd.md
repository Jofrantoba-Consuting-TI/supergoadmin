# Rotación de credenciales de BD sin conexiones huérfanas

| Campo | Valor |
| --- | --- |
| Entregable | Diseño e implementación de la rotación **manual**, **programada** y de **emergencia** de credenciales de BD |
| Estado | **Implementado en Java y .NET** · pendiente de revisión humana (rol ≠ autor) |
| Base | TO-BE §6.4 · [ADR-016 OpenBao](../adr/ADR-016-gestor-secretos-openbao.md) · [ADR-018 pooling](../adr/ADR-018-estrategia-de-pooling-por-grado.md) |
| Diagrama editable | [`diagramas/secuencia-rotacion-credenciales-bd.drawio`](diagramas/secuencia-rotacion-credenciales-bd.drawio) |
| Nivel de IA | A2 (IA redacta y construye; el humano certifica) |

## 1. El problema

Cada conexión física del pool usa un usuario temporal emitido por OpenBao. Había dos huecos:

1. **Vencimiento.** El pool ignoraba el TTL. Al vencer, OpenBao borraba el usuario, pero la conexión seguía abierta: pasaba la validación del pool y **fallaba en la consulta** (`42501`, sin permisos). Lo reproduce `sin_retiro_preventivo_la_conexion_queda_abierta_pero_inservible`.
2. **Rotación.** Nada obligaba a las réplicas a soltar las conexiones anteriores ni comprobaba que ya no existieran.

**Criterio de cierre:** una rotación está completa solo cuando la BD muestra **0 sesiones de usuarios anteriores**.

## 2. Idea central: generaciones

Cada pool pertenece a una **generación**. Rotar es abrir una generación nueva y no terminar hasta vaciar la anterior. Un registro compartido (Valkey) guarda la generación vigente y qué credenciales están en uso, **nunca sus claves**.

Avanzar la generación y anotar una credencial son operaciones atómicas entre sí. Por eso, después de avanzar, **ninguna réplica puede sumar conexiones viejas**, aunque esté atrasada: el registro la rechaza. La lista de pendientes solo puede disminuir.

## 3. Rotación ordenada (manual o programada)

```mermaid
sequenceDiagram
    autonumber
    participant CP as Plano de control
    participant RG as Registro (Valkey)
    participant RP as Réplica (aplicación + pool)
    participant OB as OpenBao
    participant BD as Base de datos

    CP->>RG: avanzar a la generación G
    RG-->>CP: anteriores en uso, U1 y U2
    loop cada segundo
        RP->>RG: ¿generación vigente?
        RG-->>RP: G
    end
    RP->>OB: pedir credencial
    OB-->>RP: U3 + clave + TTL
    RP->>RG: anotar U3 en G
    RP->>BD: abrir y probar conexión con U3
    Note over RP: Los préstamos pasan al pool G
    RP->>BD: cerrar libres ya, en uso al devolverse
    RP->>OB: revocar U1 y U2
    RP->>RG: retirar U1 y U2
    CP->>RG: ¿quedan anteriores?
    RG-->>CP: ninguna
    CP->>BD: ¿sesiones de U1 o U2?
    BD-->>CP: 0, rotación completa
```

- **Si el pool nuevo no abre**, el anterior sigue en servicio y se reintenta.
- **La aplicación no se entera:** quien esperaba una conexión del pool anterior pasa al nuevo.
- **Conexión no devuelta:** depende de la política de cierre elegida (§4).
- **Programada:** usa la misma operación. Con varias réplicas del plano de control rota una sola, la que toma el turno.

## 4. Política de cierre: esperar, limitar o forzar

El cierre de las conexiones anteriores **se decide en cada rotación**, desde el plano de control:

| Operación | Qué pasa con las transacciones en curso |
| --- | --- |
| `rotarSinForzar(empresa, rol)` | Terminan a su ritmo; vuelve de inmediato y no corta nada |
| `rotar(empresa, rol, limite)` | Tienen hasta `limite` para terminar; después se cortan |
| `rotar(empresa, rol)` | Usa el límite por defecto del constructor; `null` = sin forzar. Es la que usa la programada |
| `forzarCierre(empresa, rol)` | Corta ahora lo que siga pendiente, sin abrir otra generación ni tocar las conexiones nuevas |
| `rotarEmergencia(empresa, rol)` | Rota y corta de inmediato |
| `estado(empresa, rol)` | Solo informa cuántas conexiones anteriores quedan |

```mermaid
sequenceDiagram
    autonumber
    participant OP as Operador
    participant CP as Plano de control
    participant RG as Registro (Valkey)
    participant RP as Réplica (aplicación + pool)
    participant BD as Base de datos

    OP->>CP: rotarSinForzar
    CP->>RG: avanzar a la generación G
    CP-->>OP: en drenaje, queda 1
    Note over RP: Lo nuevo usa G, la transacción de U1 sigue
    alt La transacción termina
        RP->>BD: confirmar y cerrar la conexión de U1
        RP->>RG: retirar U1
        OP->>CP: estado
        CP-->>OP: completa, quedan 0
    else Se decide no esperar más
        OP->>CP: forzarCierre
        CP->>BD: bloquear U1 y terminar sus sesiones
        CP->>RG: retirar U1 y ordenar el cierre
        RP->>RG: ¿cierre ordenado?
        RG-->>RP: sí
        Note over RP: Cierra lo que quede del pool anterior
        CP-->>OP: completa, forzada 1
    end
```

- **`enDrenaje()`** indica que no hubo fallos, pero aún quedan conexiones anteriores. No es un error; conviene vigilarlo con `estado`.
- **Tope local opcional:** `OpcionesRotacion.limiteDrenaje` fija un máximo en la réplica. Por defecto no hay (`null`). Si se fija, prevalece sobre una rotación sin forzar.
- **Sin forzar no es sin fin:** el usuario anterior vence con su TTL y desde ahí sus consultas fallan. Una conexión recién prestada tiene al menos el 20 % del TTL por delante.

## 5. Corte forzado: réplica que no responde o clave filtrada

```mermaid
sequenceDiagram
    autonumber
    participant CP as Plano de control
    participant RG as Registro (Valkey)
    participant RP as Réplica (aplicación + pool)
    participant OB as OpenBao
    participant BD as Base de datos

    Note over CP: Límite vencido, o emergencia sin espera
    CP->>RG: avanzar a la generación G
    RG-->>CP: sigue en uso U1
    CP->>BD: bloquear U1 y terminar sus sesiones
    BD-->>CP: 0 sesiones
    CP->>OB: revocar U1
    CP->>RG: retirar U1
    CP->>BD: terminar sesiones sin usuario
    RP->>BD: consulta con la conexión de U1
    BD--xRP: error, sesión terminada
    RP->>RG: anotar credencial de la generación vieja
    RG--xRP: rechazada
    Note over RP: Crea el pool de la generación G
```

**El orden importa:** primero se corta la sesión y después se revoca. En PostgreSQL, borrar el usuario **no** cierra sus sesiones y las dejaría sin dueño.

## 6. Retiro preventivo por vencimiento

```mermaid
sequenceDiagram
    autonumber
    participant AP as Aplicación
    participant PO as Pool GO
    participant OB as OpenBao
    participant BD as Base de datos

    Note over PO: C1 llega al 70-80 % de su TTL
    AP->>PO: devolver C1
    PO->>BD: cerrar C1
    AP->>PO: pedir conexión
    PO->>OB: pedir credencial
    OB->>BD: crear usuario U2
    OB-->>PO: U2 + clave + TTL
    PO->>BD: abrir con U2 y aplicar identidad
    PO-->>AP: conexión C2
```

Funciona siempre, aunque no se configure la rotación. El porcentaje es aleatorio para que no se renueven todas a la vez.

## 7. Qué cubre cada huérfana

| Caso | Quién lo resuelve |
| --- | --- |
| Conexión libre que nadie usa | El drenaje la cierra de inmediato |
| La aplicación nunca la devuelve | Límite de la rotación, `forzarCierre` o tope local de la réplica |
| Se estaba abriendo durante la rotación | El registro la rechaza y se revoca |
| Réplica caída o sin responder | El plano de control corta sus sesiones |
| Sesión cuyo usuario ya fue borrado | Barrido final (`terminarHuerfanas`) |
| Falla la revocación en OpenBao | Sigue anotada; la próxima rotación la corta |

## 8. Uso

```java
RegistroGeneracion registro = new RegistroGeneracionValkey(jedis, "go:");
RevocadorCredencial revocador = new RevocadorCredencialOpenBao(url, token, http, Duration.ofSeconds(10));

// En cada réplica de la aplicación
var fuente = new FuenteDatosMultiTenantHikari(descriptores, proveedor, propagador, 10, modoBd, materialBd,
        OpcionesRotacion.porDefecto(registro, revocador, "app-1"));

// En el plano de control
var rotar = new RotarCredenciales(registro, descriptores, revocador,
        new TerminadorSesionesJdbc(abrirAdministrador), auditoria, Duration.ofSeconds(60)); // límite por defecto; null = no forzar nunca
ResultadoRotacion acta = rotar.rotar("empresa-a", "lectura");   // manual
rotar.rotar("empresa-a", "lectura", Duration.ofMinutes(5));      // límite propio
rotar.rotarSinForzar("empresa-a", "lectura");                    // las transacciones terminan tranquilas
rotar.estado("empresa-a", "lectura").restantes();                // ¿cuántas quedan?
rotar.forzarCierre("empresa-a", "lectura");                      // cortar lo pendiente
rotar.rotarEmergencia("empresa-a", "lectura");                  // clave filtrada
new ProgramadorRotacion(rotar, registro, this::alertarSiIncompleta)
        .programar("empresa-a", "lectura", Duration.ofHours(12)); // programada
```

En .NET los nombres son equivalentes: `FuenteDatosMultiTenantPool`, `TerminadorSesionesAdoNet`, etc. Las claves de Valkey tienen el mismo formato en ambos lenguajes.

`acta.completa()` es `false` si algo quedó vivo o no se pudo comprobar. **Una rotación incompleta que no esté `enDrenaje()` debe generar una alerta.**

## 9. Condiciones de operación

- **Tiempos:** el límite elegido debe superar la transacción más larga, y el 20 % del TTL también.
- **Capacidad:** mientras dura el drenaje conviven dos pools; la BD necesita margen de conexiones.
- **.NET:** el abridor debe usar `Pooling=false`. Si no, el driver conserva la sesión abierta al cerrar. Con rotación activa se rechaza.
- **Permisos:** el token de cada réplica y del plano de control necesita `update` en `sys/leases/revoke`. El plano de control necesita además una cuenta de BD que bloquee usuarios y termine sesiones.
- **Valkey caído:** no se abren conexiones nuevas; las existentes siguen.
- **Clave administradora de OpenBao:** rotarla no afecta a los usuarios emitidos ni exige reciclar pools.

## 10. Límites conocidos

- **Credencial estática** (SQL Server hoy, CR-G3-5): su usuario es compartido, así que no se corta en la BD. Al forzar, la propia réplica cierra esas conexiones; si no responde en 5 s, el acta lo informa como incompleto.
- **Transacción cortada:** la aplicación recibe un error de conexión. En pagos se debe **verificar el resultado antes de reintentar**.
- **Conexión prestada más tiempo que el TTL:** puede fallar; no se retira mientras está en uso.
- **Aviso por consulta:** una réplica se entera en el siguiente ciclo (1 s por defecto), no al instante.

## 11. Evidencia

| Qué se prueba | Java | .NET |
| --- | --- | --- |
| Decisiones del caso de uso | `RotarCredencialesTest` | `RotacionTests` |
| Rotación con PostgreSQL, OpenBao y Valkey reales | `RotacionSinHuerfanasTest` | `RotacionE2E` |
| Corte de sesiones en PostgreSQL, MySQL, SQL Server y Oracle | `TerminadorSesionesMotoresTest` | `TerminadorMotoresE2E` |

La rotación completa se probó de extremo a extremo en **PostgreSQL**. En los otros tres motores se probó el corte de sesiones, no el ciclo completo.
