# ADR-020 · **GO Observador**: CDC propio con Kafka y Flink

| Campo | Valor |
| --- | --- |
| Estado | **Propuesta** (validada por laboratorio solo en PostgreSQL) |
| Fecha | 2026-12-28 |
| Decisores | Arquitectura + Seguridad + SRE/Operaciones |
| Nivel de IA | A2 (IA redacta; humano decide y certifica) |
| Spikes | SPK-06 (viabilidad) · SPK-08 (plano de control y credenciales) · [SPK-07 (frente a Debezium 3.8)](../fase-0/spikes/SPK-07-go-observador-vs-debezium.md) · [SPK-09 (autocommit)](../fase-0/spikes/SPK-09-atribucion-autocommit.md) · los cuatro con decisión **GO** (2026-12-29), solo PostgreSQL y cambios en continuo. También con **GO** (2026-12-29), solo PostgreSQL: [SPK-10 (huecos)](../fase-0/spikes/SPK-10-recuperacion-de-huecos.md) y [SPK-11 (carga inicial y esquema)](../fase-0/spikes/SPK-11-carga-inicial-y-esquema.md) |
| Alcance | El CDC como producto **no está en la línea base** (solo el DAM, `RF-G3-06`): requiere control de cambios antes del build → CR-004, en borrador |
| Relacionado | [ADR-013 Valkey](ADR-013-registro-valkey-concesiones.md) · [ADR-016 OpenBao](ADR-016-gestor-secretos-openbao.md) · [ADR-019 Observabilidad](ADR-019-observabilidad-opentelemetry.md) · [ADR-018 Pooling](ADR-018-estrategia-de-pooling-por-grado.md) · [ADR-014 Oracle](ADR-014-estrategia-oracle.md) · `GO-07` (atribución/auditoría) · lab [`go-observador`](../../../labs/go-observador/README.md) |

## Contexto

GO es el intermediario entre la aplicación y la BD: sabe **qué usuario final** ejecuta cada operación. Pero no ve todo: un DBA conectado directamente, un proceso por lotes o los efectos de un trigger no pasan por GO. El log de transacciones de la BD tiene el caso inverso: contiene **todos los cambios confirmados**, pero no al usuario final.

Se buscan tres soluciones de BD, distintas entre sí, que pueden compartir la captura:

| Solución | Pregunta que responde |
| --- | --- |
| **DAM** | ¿Hay actividad anormal ahora? |
| **Auditoría de operaciones** | ¿Quién cambió qué, y puedo demostrarlo años después? |
| **Performance Data Analyzer (PDA)** | ¿Por qué la BD está lenta? |

La misma captura permite además ofrecer **streaming a organizaciones con sistemas cerrados**, con un modelo canónico.

Restricciones fijadas por el dueño del producto:

- La auditoría **no** vive en la BD transaccional, sino en almacenamiento para grandes volúmenes.
- La captura **no** forma parte de la transacción ni ocupa los hilos principales.
- El CDC es **propio**, usa Kafka y Flink, y **escala horizontalmente**.
- La conciliación en Flink **no duplica** operaciones.

## Decisión

### D1 · Dos capturas que se concilian

```mermaid
flowchart LR
  APP[App] --> GO["GO<br/>captura en segundo plano"] --> BD[(BD transaccional)]
  BD -->|log de transacciones| OBS["GO Observador<br/>un dueño por fuente"]
  GO -->|quién| K[[Kafka]]
  OBS -->|qué cambió| K
  K --> F["Flink<br/>duplicados · huecos · atribución · traducción"]
  F --> AUD[Auditoría]
  F --> DAM[DAM]
  F --> CAN[Eventos canónicos]
```

- **GO** aporta el usuario final; **GO Observador** aporta el cambio. Se unen por el **número de transacción**.
- Un cambio sin evento de GO se marca **`SIN_GO`**. Es una señal para el DAM, no un error que se descarte.
- El log de transacciones **no contiene los `SELECT`**. Las lecturas solo se conocen por GO; las que lo evitan requieren la auditoría nativa del motor.
- El PDA comparte la plataforma, pero lee estadísticas del motor, no este log.

### D2 · GO captura sin bloquear

GO pide el número de transacción **en el mismo envío que el `commit`** y deja el evento en una cola en memoria que nunca espera. Si la cola se llena, el evento se descarta y se cuenta: la aplicación no se frena y el cambio llega igual por el log, como `SIN_GO`.

### D3 · Escala: un dueño por fuente

Los observadores se reparten las fuentes con un grupo de consumidores de Kafka (partición = fuente). Un `transactional.id` por fuente hace que Kafka **rechace a un dueño anterior** que reviva. El log de una BD es una secuencia ordenada: añadir observadores ayuda **hasta tener uno por fuente**, no más.

### D4 · No perder y no duplicar

- **No perder:** a la BD solo se le confirma la posición que Kafka ya guardó. También se guarda la posición dentro de una transacción grande a medias, así que al volver no se publica nada dos veces.
- **No duplicar:** como segunda barrera, Flink elimina repetidos por `fuente + encarnación + posición del commit + n.º`. **Nunca por contenido:** dos pagos iguales son dos pagos.
- **Saber si falta algo:** cada transacción lleva su total de cambios y apunta a la anterior.

### D5 · Ante saturación, proteger la BD y declarar el hueco

La retención de log se limita en el motor. Si el observador se atrasa más que ese límite, la BD **sigue operando** y el observador publica un `HUECO` con su rango. Nunca se presenta como completa una auditoría que no lo es.

### D6 · Réplica dedicada para las BD muy transaccionales

El observador lee desde una réplica cuando la carga lo justifique. Las cifras de réplica son del lector anterior; falta repetirlas.

### D7 · Modelo canónico en Flink, solo de salida

Flink traduce cambios de tablas a eventos de negocio, por dominio. El flujo es de solo lectura: no se escribe en el sistema cerrado.

### D8 · El evento lleva su origen, y cuánto lleva es configurable

Cada cambio incluye siempre esquema, tabla, posición propia y versión de la tabla (`es`). La descripción completa (base, motor, versión, clave primaria, columnas y tipos) se publica **una vez por versión** en `*.esquemas`, y Flink la une. Con el ajuste `incluir`, esos datos viajan además dentro de cada cambio, para quien consume sin Flink.

### D9 · Plano de control y planos de datos

```mermaid
flowchart LR
  AD[Administrador] --> PG[(PostgreSQL central<br/>verdad, validación e historial)]
  PG --> C["Plano de control<br/>varias réplicas"]
  C -->|configuración y aviso| R[(Caché Redis/Valkey)]
  R --> D["Planos de datos<br/>GO Observador"]
  D -->|eventos de estado| R --> C --> PG
  PG -.->|respaldo si la caché falla| D
  D --> K[[Kafka]]
```

- **Compartida y personalizada:** perfil `general` < perfil compartido < ajuste propio de la fuente.
- **La validación vive en PostgreSQL:** un ajuste inválido no llega a existir. Cada cambio queda en el historial con autor y revisión.
- **Escala:** los planos de datos se agrupan (`grupo`) y se reparten las fuentes; agregar una fuente no reinicia nada. Un cambio solo reabre la fuente afectada.
- **El plano de control no toca los datos:** si cae entero, la captura sigue.
- La caché usa el protocolo Redis; por defecto Valkey (ADR-013), probado también con Redis 7.4.

### D10 · Credenciales: OpenBao y el SDK de GO

- En la configuración solo se guarda una **referencia** a OpenBao; la BD central rechaza cualquier otra cosa.
- Catálogo y slot usan `ClienteGo`. La conexión de replicación es dedicada y **el SDK aún no la ofrece**: se abre con sus mismos puertos y se anota en su registro de generaciones, así que `RotarCredenciales` también la alcanza.
- El usuario temporal **no puede leer tablas**: solo tiene permiso de replicación y catálogo. Aun así, el log contiene los datos.
- **Primero se obtiene la credencial nueva y después se suelta la actual.** Si OpenBao o la caché fallan, lo que lee sigue leyendo; no se abre ninguna conexión nueva sin registrar.

## Evidencia

Laboratorio del 2026-12-28, PostgreSQL, dos BD y tres observadores en un solo equipo. **Las cifras comparan opciones; no dimensionan producción.**

| Prueba | Resultado |
| --- | --- |
| Matar observador, Flink o Kafka; revivir un dueño congelado | **0 perdidas, 0 duplicadas, 0 mal atribuidas** en 36 497 filas |
| Repetidos forzados en el log crudo (`REENVIAR=true`) | 3 682, todos eliminados por Flink |
| Filas escritas sin pasar por GO | 1 056, todas señaladas |
| Evento canónico | 32 931 pagos, un `PagoRegistrado` por cada uno |
| Retención agotada | La BD siguió operando; faltaron 588 operaciones, las mismas que declara el hueco |
| Costo en la aplicación | +4 % en p50 y **+9 % en p99** (+0,17 ms); en una corrida previa, +8 % y +13 % |
| Velocidad del lector mejorado (SPK-07) | 272 000 transacciones pequeñas/s; 200 MB/s de log en inserción masiva. La BD generó 93–97 MB/s en la prueba anterior |
| Frente a Debezium 3.8 (SPK-07) | **2,6 a 6,2 veces** más rápido, menor p99 y 5 a 10 veces menos CPU; empate en pérdidas e impacto en la BD |
| Con el mismo contenido por evento (SPK-07 §4 bis) | **3,5 a 5,3 veces** más rápido; p99 menor a 1 000 y 10 000 tps, empate a 5 000 |
| Cambio de configuración, de guardar a aplicado | 22–130 ms con todo sano; hasta unos 5 s si la caché no responde |
| Caída de la caché, de una réplica o de todo el plano de control | La captura sigue; 0 perdidas y 0 duplicadas |
| Rotación de credenciales con carga | Ordenada en menos de 2 s y sin sesiones anteriores; tras una de emergencia vuelve a leer en 1,6 s; relevo normal: 9 ms sin leer |
| Impacto en la BD principal | −19 % de tps leyendo del principal; **−6 %** leyendo de la réplica |

## Consecuencias

**A favor:** une al usuario final con el cambio real y detecta lo que evita a GO; una sola captura sirve a varias soluciones; la aplicación no depende de Kafka ni de Flink para confirmar; abre la línea de streaming para sistemas cerrados.

**En contra / a gobernar:**

- **Costo:** no cumple la meta propuesta de menos de 1 % en p99. Hay que medirlo con transacciones reales y acordar una meta.
- **Operación:** Kafka y Flink son infraestructura nueva que hay que operar, asegurar y dar en alta disponibilidad, también en BYOC.
- **Mantenimiento:** un lector propio por motor obliga a seguir los cambios de cada motor.
- **Riesgo de seguridad:** el log lleva **datos de negocio y PII en claro**. Kafka, los puntos de control de Flink y el almacenamiento quedan dentro del perímetro sensible.
- **Permisos:** el observador necesita leer el log de toda la BD. Es una credencial de alto privilegio.

## Alternativas consideradas

| Opción | Evaluación |
| --- | --- |
| **Tabla de auditoría en la misma BD** | Rechazada: carga la BD transaccional y queda al alcance de su administrador. |
| **Conceder acceso solo tras guardar el evento** | Rechazada: ata la aplicación a la disponibilidad de la auditoría. |
| **Solo GO, sin CDC** | Insuficiente: no ve accesos directos ni efectos de triggers. |
| **Solo CDC, sin GO** | Insuficiente: no conoce al usuario final. |
| **Debezium u otro CDC del mercado** | Rechazada como producto: se quiere un CDC propio que atribuya con GO, y en PostgreSQL el lector propio lo supera (SPK-07). Debezium sigue ofreciendo más: otros motores y años de uso en producción. Queda abierta como **componente interno temporal para Oracle**. |
| **Log de sentencias del motor para obtener la transacción** | Rechazada: +46 % en p50 y +21 % en p99. |
| **Consulta aparte para obtener la transacción** | Rechazada: +20 % en p50, por la ida y vuelta adicional. |
| **Escribir el usuario en el log dentro de la transacción** (`pg_logical_emit_message`) | No probada. Evitaría perder al usuario si la aplicación muere, pero mete la captura en la transacción, contra la restricción fijada. |

## Pendientes

Bloquean el uso para auditoría:

1. **Autocommit:** resuelto en laboratorio para PostgreSQL y Java ([SPK-09](../fase-0/spikes/SPK-09-atribucion-autocommit.md)): GO pide el número en el mismo envío que la sentencia. Falta .NET, decidir si se capturan las lecturas y llevarlo al SDK.
2. **Recuperación del hueco:** funciona en laboratorio para PostgreSQL ([SPK-10](../fase-0/spikes/SPK-10-recuperacion-de-huecos.md)), a partir del log archivado y un respaldo. Falta automatizar la instancia de rescate y darle credenciales de OpenBao. Exige que cada BD archive su log.
3. **Muerte de la aplicación** entre el `commit` y el envío: el cambio se conserva, sin usuario. Hay que distinguirlo de un acceso que evitó a GO.
4. **Cifrado de campos sensibles** y control de acceso en Kafka, Flink y almacenamiento.
5. **Alta disponibilidad:** caída del coordinador de Flink, pérdida de un nodo de Kafka y cambio de principal a réplica en la BD.
6. **Alertas de integridad** `CADENA_ROTA` e `INCOMPLETA`: existen, pero ninguna prueba las provocó.

Condicionan el alcance:

7. **SQL Server, MySQL y Oracle:** sin probar. Cada uno necesita su propia validación. Propuesta: lector propio para SQL Server y biblioteca de lectura del log para MySQL.
8. **Carga masiva:** confirmar en un equipo realista que el lector mejorado la sostiene; en laboratorio ya lo hace.
   También adaptar la ventana de red a la latencia entre la BD y el observador.
9. **Capacidad de Flink** y duplicados con más de 1 hora de atraso. La carga inicial y los cambios de esquema funcionan en laboratorio ([SPK-11](../fase-0/spikes/SPK-11-carga-inicial-y-esquema.md)); falta probarlos con tablas de millones de filas.

10. **SDK de GO:** incorporar la conexión de replicación dedicada, en Java y .NET.
11. **OpenBao en serio:** el laboratorio usa modo desarrollo, sin TLS y con un testigo en archivo. Falta autenticación de carga de trabajo (AppRole o Kubernetes) y su renovación.
12. **Alta disponibilidad de PostgreSQL central y de la caché.** Restaurar la BD central a una revisión anterior exige vaciar la caché: esta no acepta revisiones menores.
13. **Arranque en frío sin caché:** espera a que vuelva (falla cerrado, ADR-013). Decidir si es aceptable.
14. **Retirar una fuente no borra su slot** y la BD seguiría reteniendo log hasta el límite: falta el flujo de baja.
15. **API y consola de administración**, con permisos por empresa: hoy se administra por SQL.

**Fuera de este ADR**, cada uno con su propia decisión: almacenamiento de auditoría (formato, inmutabilidad y retención), DAM y PDA.

## Criterio de cierre

Pasa a **Aceptada** cuando los pendientes 1 a 6 estén resueltos y probados en PostgreSQL, exista una meta de latencia acordada y medida, y ARQ + SEG la refrenden (rol ≠ autor). Los demás motores se aceptan uno a uno.

---
*ADR-020 (propuesta). Asistido por IA (A2); lo deciden ARQ/SEG/SRE (rol ≠ autor).*
