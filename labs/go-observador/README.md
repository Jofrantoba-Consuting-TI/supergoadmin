# Laboratorio · GO Observador (CDC propio + Kafka + Flink)

Prueba corta: decide si vale la pena construir **GO Observador**. No es producto: sin TLS, sin contraseñas y con datos sintéticos. No publica puertos ni usa otros contenedores.

```mermaid
flowchart LR
  APP[App] --> GO[GO: captura en segundo plano] --> A[(banco-a)] & B[(banco-b)]
  A & B -->|log de transacciones| O[3 observadores<br/>un dueño por fuente]
  O --> K[[Kafka: cdc.crudo]]
  GO --> G[[Kafka: go.operaciones]]
  K & G --> F[Flink: duplicados · huecos · atribución · traducción]
  F --> AU[[auditoria.conciliada]] & P[[canonico.pagos]] & AL[[cdc.alertas]]
```

La configuración y las credenciales no están en el observador:

```mermaid
flowchart LR
  PG[(pg-control)] --> C[control-1 y control-2] --> R[(caché)] --> O[observadores]
  O -->|estado| R
  OB[OpenBao] -->|usuario temporal| O
```

## Uso

Requiere Docker con unos 6 GB libres, Java 21, Maven y bash. Dura unos 20 minutos. Con poca memoria, ejecutar los escenarios por tandas: `subir`, `base`, los que se quieran y `bajar`.

```bash
# Antes, una vez: instalar go-contracts, go-crypto, go-control-plane, go-adapters y go-sdk (mvn install en modules/)
mvn -q package
bash lab.sh fallas      # escenarios con verificación
bash lab.sh cdc         # carga inicial, cambios de esquema y recuperación de huecos; después de "subir" y "base", unos 20 minutos
bash lab.sh medidas     # latencia, capacidad y réplica; ejecutar después de "fallas"
bash lab.sh bajar       # elimina solo los contenedores y volúmenes de este laboratorio
```

### Administrar

```sql
-- En la BD central. Cada cambio queda en "historial" y se aplica solo en las fuentes afectadas.
update perfil set ajustes = ajustes || '{"incluir":["ts","motor","bd","pk"]}' where nombre = 'banca';  -- compartido
update fuente set ajustes = '{"lote":20000}' where fuente = 'banco-b';                                 -- propio
update fuente set activa = false where fuente = 'banco-b';                                             -- pausa
select * from desatendida;                                                                             -- fuentes sin lector
insert into carga (grupo, fuente, tabla) values ('cdc', 'banco-a', '*');                               -- carga inicial
select * from carga;                                                                                   -- su avance
```

## Cómo funciona

| Necesidad | Mecanismo |
| --- | --- |
| Repartir fuentes entre observadores | Grupo de consumidores de Kafka: partición = fuente |
| Que un dueño anterior no publique | `transactional.id` por fuente: Kafka rechaza al anterior |
| No perder ante una caída | Al motor se le confirma solo lo que Kafka ya guardó |
| No publicar dos veces | La posición se guarda junto con los cambios, también a mitad de una transacción grande |
| No duplicar | Flink identifica por `fuente + encarnación + posición + n.º`, nunca por contenido |
| Saber si falta algo | Cada transacción apunta a la anterior; si el motor descarta log, se declara un `HUECO` |
| Configurar sin reiniciar | PostgreSQL central → plano de control → caché; solo se reabre la fuente que cambió |
| No guardar claves | OpenBao emite un usuario temporal por conexión; rotar en GO también alcanza al CDC |
| Distinguir tablas homónimas | Esquema y versión de tabla en cada cambio |
| Rellenar un hueco | Se relee el log archivado desde un respaldo restaurado aparte ([SPK-10](../../docs/gobierno/fase-0/spikes/SPK-10-recuperacion-de-huecos.md)) |
| Copiar una tabla sin detenerla | Lotes con su *snapshot*; Flink los une con el log ([SPK-11](../../docs/gobierno/fase-0/spikes/SPK-11-carga-inicial-y-esquema.md)) |
| Seguir tras un `ALTER` | Se compara cada versión de la tabla y, si `recargar` está activo, se vuelve a leer |
| Saber quién fue | GO pide el número de transacción **en el mismo envío que el `commit`**, o que la sentencia si hay autocommit ([SPK-09](../../docs/gobierno/fase-0/spikes/SPK-09-atribucion-autocommit.md)) |

El verificador compara contra la BD. Cada fila lleva el usuario real en `ref`, así que una atribución equivocada se detecta.

## Resultados · 2026-12-28

Verificación acumulada, desde cero. 36 497 filas en la BD al terminar el escenario zombi.

| Escenario | Perdidas | Duplicadas | Mal atribuidas |
| --- | :--: | :--: | :--: |
| Sin fallas | 0 | 0 | 0 |
| Matar al observador dueño (2 veces) | 0 | 0 | 0 |
| Matar el TaskManager de Flink | 0 | 0 | 0 |
| Matar Kafka | 0 | 0 | 0 |
| Congelar al dueño 18 s y revivirlo | 0 | 0 | 0 |

- Hubo **3 682 cambios repetidos** en el log crudo; Flink los eliminó todos.
- **1 056 filas escritas sin pasar por GO**: todas quedaron señaladas.
- Un `PagoRegistrado` por cada pago (32 931), a partir de tres tablas.
- **Retención agotada:** el motor descartó log y siguió operando. Faltaron exactamente las 588 operaciones del hueco, con una alerta `HUECO_DECLARADO`. En este escenario `RESULTADO FAIL (3)` es lo esperado.

### Costo en la aplicación (transacción de 3 sentencias)

| Forma de obtener el número de transacción | p50 | p99 |
| --- | --: | --: |
| Sin captura | 0,860 ms | 1,851 ms |
| **GO junto al commit** (elegida) | 0,897 ms | 2,024 ms |
| GO en consulta aparte | 1,035 ms | 2,070 ms |
| Log del motor | 1,259 ms | 2,244 ms |

La elegida suma 4 % en p50 y 9 % en p99 (8 % y 13 % en una corrida previa). **No cumple la meta propuesta de menos de 1 % en p99.** La red del laboratorio es casi nula, por lo que el porcentaje sobre transacciones reales, más largas, debería ser menor; falta medirlo.

### Capacidad (1 CPU por observador)

| Carga por BD | Genera | 1 observador para 2 BD | 1 observador por BD |
| --- | --: | --: | --: |
| Muchas transacciones pequeñas (~12 500 tps) | 4,7 MB/s | 8,6 MB/s | 8,7–10,1 MB/s |
| Inserción masiva | 93–97 MB/s | 41–43 MB/s | 65 MB/s |

- **Con carga masiva el CDC no alcanza.** Solo interpretar el log, sin publicar, llega a 87 MB/s en esta máquina: ese es el techo de un lector.
- Más observadores ayudan hasta tener uno por fuente. Un tercero no acelera nada.

### Leer desde una réplica (media de 3 rondas)

| Quién lee | tps en el principal | |
| --- | --: | --: |
| Nadie | 11 939 | |
| Observador en el principal | 9 630 | −19 % |
| Observador en la réplica | 11 182 | −6 % |

Todo comparte un solo equipo: las cifras sirven para comparar opciones, **no para dimensionar producción**.

> **Actualización 2026-12-29:** estas cifras son del primer lector (commit `fe32bde`). El lector mejorado sostiene unos 200 MB/s en carga masiva y supera a Debezium 3.8; ver [SPK-07](../../docs/gobierno/fase-0/spikes/SPK-07-go-observador-vs-debezium.md) y [`comparacion/`](comparacion/comparar.sh).

> **Actualización 2026-12-29 (2):** con plano de control y OpenBao se repitieron todos los escenarios, más `credenciales` y `control`: 0 perdidas, 0 duplicadas y 0 mal atribuidas; en `retencion` faltaron exactamente las 578 operaciones declaradas.

> **Actualización 2026-12-29 (3):** tras agregar la recuperación de huecos, la carga inicial y los cambios de esquema se repitieron todos los escenarios de `fallas` con el mismo resultado; en `retencion` faltaron exactamente las 548 operaciones declaradas. Las mediciones frente a Debezium **no** se repitieron con esta versión.

## Lo que NO prueba

- **SQL Server, MySQL y Oracle.**
- Escritura en S3/Parquet, SIEM y cifrado de campos.
- Copia de tablas de millones de filas.
- **Capacidad de Flink:** la prueba de capacidad termina en Kafka.
- Caída del JobManager: hoy requiere reenviar el trabajo. Hace falta alta disponibilidad.
- Caída de un nodo de Kafka con réplicas: hay un solo nodo.
- **Muerte de la aplicación** entre el commit y el envío del evento de GO: el cambio quedaría como `SIN_GO`.
- Autocommit en .NET, `CallableStatement`, `COPY`, el uso directo de la conexión del driver y los `select` que escriben por dentro: quedarían `SIN_GO` (SPK-09).
- Un duplicado que llegue más de 1 hora después: Flink ya lo habrá olvidado.
- Cambio de principal a réplica en la BD: la `encarnación` se fija a mano.
- Recuperar un hueco **sin log archivado ni respaldo**: solo se recupera el estado final, con una recarga.
- `CADENA_ROTA` e `INCOMPLETA` nunca se dispararon, y ninguna prueba las provoca.
