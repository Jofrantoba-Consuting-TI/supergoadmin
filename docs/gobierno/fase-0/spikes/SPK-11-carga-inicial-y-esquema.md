# SPK-11 · Carga inicial y cambios de esquema

| Campo | Valor |
| --- | --- |
| Pregunta | ¿Se puede copiar una tabla sin detener la BD, seguir con sus cambios y sobrevivir a un cambio de esquema? |
| Alcance | PostgreSQL 18. Laboratorio aislado `labs/go-observador` |
| Origen | ADR-020, pendiente 9 · CR-004, `RF-CDC-05`, `RF-CDC-06`, `AC-CDC-04` y `AC-CDC-05` |
| Nivel de IA | A2 (IA redacta; humano decide) |

## 1. Criterios, fijados antes de medir

| Id | Criterio |
| --- | --- |
| I1 | Con escrituras, borrados, cambios de clave primaria y `truncate` durante la carga, la copia final es idéntica a la BD, columna por columna |
| I2 | Si mueren el cargador, el lector o Flink durante la carga, el resultado es el mismo y no se empieza de cero |
| I3 | La captura de cambios no se detiene durante la carga y no se escribe nada en la BD de origen |
| I4 | Agregar, quitar, renombrar y cambiar de tipo una columna, con carga: 0 operaciones perdidas o mal interpretadas, y la copia vuelve a ser idéntica |
| I5 | Lo mismo si el cambio de esquema ocurre con el lector detenido y log acumulado |

## 2. Cómo funciona

```mermaid
flowchart LR
  S[Solicitud en la BD central] --> C["Cargadores<br/>se reparten tramos"]
  BD[(BD de origen)] -->|"lotes, solo lectura"| C --> F
  BD -->|log de transacciones| O[GO Observador] --> F
  F["Flink<br/>une por fila"] --> K[[copia.filas]]
  O -->|cambio de esquema| C
```

- **Unión exacta.** Cada lote viaja con el *snapshot* con que se leyó. Ese dato dice qué transacciones ya incluye, así que un cambio nunca se aplica dos veces ni se omite, llegue en el orden que llegue.
- **Escala y continuidad.** El avance de cada tramo está en la BD central. Si un cargador muere, otro sigue desde el último lote.
- **Nada se escribe en el origen.** La carga usa una credencial propia de OpenBao, que solo puede leer. La del lector del log sigue sin poder leer tablas.
- **Cambio de esquema.** El lector compara cada versión con la anterior, describe la diferencia y alerta `ESQUEMA_CAMBIADO`. Distingue un renombre de quitar y agregar.
- **Recarga automática** (ajuste `recargar`). Un `ALTER` puede cambiar filas sin que el log lo diga, por ejemplo con un valor por defecto. Por eso la tabla se vuelve a leer.

## 3. Resultado (2026-12-29)

| Criterio | Resultado | |
| --- | --- | :-: |
| I1 | 12 tablas en dos BD, idénticas columna por columna, con borrados, cambios de clave y `truncate` durante la carga | ✅ |
| I2 | Mismo resultado tras matar un cargador, el lector y Flink a media carga; el tramo interrumpido se retomó donde iba | ✅ |
| I3 | 218 107 filas en 15,4 s con la aplicación activa; captura en p50 de 7,5 a 8,6 ms; credencial solo de lectura | ✅ |
| I4 | 6 cambios de esquema por BD con carga: 0 operaciones perdidas o mal interpretadas, y copia idéntica | ✅ |
| I5 | 5 cambios más por BD con los lectores detenidos, incluido renombrar la clave primaria: igual | ✅ |

I4 e I5 se comprobaron con 5 482 operaciones: cada evento se comparó con lo que la BD respondió al escribir. Además, 20 000 historias generadas al azar y entregadas en desorden terminan siempre iguales a la tabla.

La medición de I3 es una sola corrida. El p99 no permite comparar: hubo un pico de 1,4 s **antes** de la carga y 75 ms durante ella.

**Error corregido en el decodificador, anterior a este spike.** En tablas con la identidad de réplica por defecto, PostgreSQL solo envía la clave anterior. El lector publicaba:

- las demás columnas del valor anterior como nulas, cuando no se conocen;
- un valor grande sin cambios como nulo, si a la vez cambiaba la clave.

Las pruebas previas no lo veían porque sus tablas envían la fila anterior completa. Ahora las columnas no informadas se omiten o se marcan `sinCambios`.

## 4. Límites

- **Un `ALTER` solo se nota con el siguiente cambio en esa tabla.** Si nadie escribe en ella, la copia queda atrasada hasta entonces.
- **Las filas que modifica un `ALTER` no son eventos:** la recarga deja la copia correcta, pero la auditoría no muestra esos cambios de valor.
- **Cambiar la clave de una fila con un valor grande sin modificar** obliga a releer la tabla entera (alerta `FILA_INCOMPLETA`). Se evita con `REPLICA IDENTITY FULL`. Si es frecuente en tablas grandes, es caro.
- Las tablas sin clave primaria se rechazan. Las columnas generadas no se copian.
- **Sin probar:** tablas de millones de filas, particionadas, otros motores y la capacidad de Flink para mantener copias grandes.
- La copia contiene datos de negocio en claro, igual que el log.

## 5. Reproducir

```bash
mvn -q package               # incluye la prueba de historias al azar
bash lab.sh subir && bash lab.sh base && bash lab.sh impacto && bash lab.sh esquema && bash lab.sh bajar
bash lab.sh subir && bash lab.sh base && bash lab.sh copia && bash lab.sh bajar
```

## 6. Decisión *(acto humano A0 — `MGT-05`)*

- **Propuesta de la IA:** GO para PostgreSQL.
- **Decisión:** ✅ **GO**, solo PostgreSQL · **Decisor (A0):** Jonathan Franchesco Torres Baca · **Fecha:** 2026-12-29
