# Bitácora · SPK-07 — GO Observador frente a Debezium 3.8 (PostgreSQL)

| Campo | Valor |
| --- | --- |
| Spike | **SPK-07** (del registro) · Caja **BOX 3** · IA **A2** |
| Alcance | **Solo PostgreSQL** y solo cambios en continuo (sin carga inicial) |
| Precede | [ADR-020](../../adr/ADR-020-go-observador-cdc.md) · SPK-06 |
| Referencia | [Debezium 3.8](https://debezium.io/documentation/reference/3.8/) (3.8.0.Final) |
| Regla | `TEMPO MGT-05`: sin decisión **go/pivot/kill** registrada, no termina |

## 1. Hipótesis

> Un lector propio puede **superar a Debezium 3.8 en PostgreSQL** en velocidad y retraso, con los mismos recursos y sin perder ni duplicar cambios.

## 2. Criterios, fijados antes de medir

Se compara contra la **mejor** configuración de Debezium que encontremos, no contra la de fábrica.

| # | Criterio | GO si |
| :--: | --- | --- |
| C1 | Velocidad al ponerse al día, en las tres cargas (transacciones pequeñas, masiva y financiera) | ≥ **1,3 veces** Debezium en cada una |
| C2 | Retraso p99 a ritmo constante, desde la BD hasta un consumidor de Kafka | ≤ Debezium |
| C3 | Pérdidas y duplicados, sin fallas y matando el proceso | **0 y 0** |
| C4 | Transacciones por segundo de la BD mientras se la lee | No menores que con Debezium (tolerancia 3 %) |
| C5 | CPU por millón de cambios | ≤ Debezium |

- **GO:** se cumplen los cinco.
- **PIVOT:** falla C1, C2, C4 o C5. Usar Debezium como lector y concentrar lo propio en GO, conciliación y evidencia.
- **KILL del lector propio:** falla C3 y no tiene arreglo.

## 3. Reglas para que la comparación sea justa

- Misma BD, mismo Kafka, misma CPU y memoria; ambos con **exactly-once** activo.
- **El mismo tramo de log** para los dos: cada corrida parte de una copia del mismo slot.
- El proceso arranca de cero en cada corrida y el orden se alterna.
- Un solo medidor para ambos, desde Kafka y leyendo solo lo confirmado.
- La velocidad se calcula sobre la **segunda mitad** de los cambios, para no castigar el calentamiento de Java.

## 4. Resultado · 2026-12-29

Medianas de 3 corridas por sistema (4 en C4), con 2 CPU y 1 GB para cada uno.

**C1 · Velocidad** (cambios por segundo)

| Carga | GO Observador | Debezium, mejor ajuste | Ventaja | Debezium con 4 CPU y 2 GB (1 corrida) |
| --- | --: | --: | :--: | --: |
| Transacciones pequeñas | 271 903 | 104 197 | **2,6×** | 118 831 |
| Inserción masiva | 610 749 (200 MB/s de log) | 98 238 (32 MB/s) | **6,2×** | 140 489 |
| Financiera (3 cambios por transacción) | 395 667 | 83 499 | **4,7×** | 87 921 |

**C2 · Retraso de extremo a extremo** (ms)

| Ritmo | GO p50 / p99 / máx. | Debezium p50 / p99 / máx. |
| --: | :--: | :--: |
| 1 000 tps | 3,1 / **8,1** / 33 | 5,0 / 12,1 / 20 |
| 5 000 tps | 3,2 / **7,3** / 47 | 6,1 / 12,7 / 18 |
| 10 000 tps | 3,7 / **8,5** / 48 | 7,0 / 13,0 / 32 |

**C3 a C5**

| Criterio | GO Observador | Debezium | |
| --- | :--: | :--: | --- |
| C3 · Perdidos y repetidos | 0 y 0 | 0 y 0 | **Empate** |
| Tiempo hasta completar la carga con caídas (pequeñas · masiva · transacciones de 500 000 filas) | 20 · 25 · 27 s | 29 · 67 · 63 s | A favor |
| C4 · tps de la BD (sin lector: 16 054) | 14 868 | 14 558 | **Empate** (+2 %) |
| C5 · Segundos de CPU por millón de cambios | 2,6–5,5 | 25,7–34,9 | 5 a 10 veces menos |

**Los cinco criterios se cumplen.** Con el lector nuevo se repitió la batería de fallas del laboratorio con Flink: 0 perdidas, 0 duplicadas y 0 mal atribuidas en los cinco escenarios, y un hueco de 638 operaciones declarado con exactitud.

### De dónde sale la ventaja

1. **Lectura en bloque.** PostgreSQL envía un paquete por transacción, y un lector siempre despierto lo limita a unas 85 000 por segundo. Con flujo intenso, GO Observador limita la ventana de red y espera 3 ms; PostgreSQL agrupa los envíos y también trabaja menos.
2. **De bytes a bytes.** El JSON se escribe sin crear objetos intermedios.
3. **Lotes según el costo de confirmar.** Con flujo tranquilo se confirma enseguida; con flujo intenso se agrupa.

## 4 bis. Repetición con contenido equivalente

**Motivo:** en §4 nuestro evento llevaba menos datos que el de Debezium. **Reglas fijadas el 2026-12-29, antes de medir:**

- Los criterios son **los mismos C1–C5 del §2** y se juzgan sobre el formato **completo**, donde cada cambio lleva la misma información que el de Debezium. El formato por referencia se mide aparte, solo como dato.
- El lector es el definitivo: configuración desde el plano de control y credenciales de OpenBao.
- Debezium se mide de nuevo, en las mismas condiciones y con sus mejores ajustes de §4.

**Resultado (2026-12-29): C1 a C5 se cumplen; C2 a 5 000 tps, por poco.** Medianas, 2 CPU y 1 GB cada uno.

| C1 · cambios por segundo | GO completo | Debezium | Ventaja | Frente al mejor Debezium de todo el día | GO por referencia |
| --- | --: | --: | :--: | :--: | --: |
| Transacciones pequeñas | 254 777 | 73 839 | **3,5×** | 2,4× | 280 047 |
| Inserción masiva | 517 241 | 97 669 | **5,3×** | 5,1× | 503 187 |
| Financiera | 376 344 | 78 505 | **4,8×** | 4,5× | 335 196 |

| C2 · retraso p50 / p99 / máx. (ms) | GO completo | Debezium | Corridas válidas |
| --: | :--: | :--: | :--: |
| 1 000 tps | 4,1 / **10,9** / 38 | 6,6 / 15,5 / 27 | 3 y 3 |
| 5 000 tps | 4,9 / **15,3** / 49 | 7,7 / 16,5 / 30 | 4 y 4 |
| 10 000 tps | 4,7 / **13,2** / 51 | 9,5 / 22,8 / 43 | 3 y 4 |

| Criterio | GO completo | Debezium |
| --- | :--: | :--: |
| C3 · perdidos y repetidos (3 tipos de caída, 2 corridas cada uno) | 0 y 0 | 0 y 0 |
| Tiempo con caídas (pequeñas · masiva · 500 000 filas) | 22 · 35 · 40 s | 31 · 96 · 96 s |
| C4 · tps de la BD (sin lector: 8 029) | 7 682 | 7 892 (−2,7 %, dentro de la tolerancia) |
| C4 sin esperar al disco (dato adicional) | 21 131 | 20 452 |
| C5 · segundos de CPU por millón | 3,9–8,3 | 29,6–39,2 |

- **Tamaño del evento** (valor y clave): 402–543 bytes contra 576–720. Llevan la misma información; Debezium repite cada hora en tres unidades y usa nombres más largos.
- **A 5 000 tps la diferencia (15,3 contra 16,5) es menor que la variación entre corridas** (10–38 contra 14–414): debe leerse como empate.
- **El equipo estuvo más lento y ruidoso** que en §4: poca memoria libre y un disco que se frenaba. Por eso se incluye la columna contra el mejor Debezium del día.
- **Descartes, con la misma regla para ambos:** 7 corridas de retraso medidas a la vez por un error de operación, reconocibles por el conteo de filas ajenas (ahora un candado lo impide); las que no alcanzaron el ritmo pedido; una nuestra durante un diagnóstico de disco; y la primera medición de C4, con la BD frenada a 1 700 tps con o sin lector.


## 5. Lo que esta prueba NO permite afirmar

- **No somos "mejores que Debezium" en general.** Lo superamos en velocidad, retraso y CPU, en PostgreSQL, en un solo equipo y con cambios en continuo.
- **Debezium hace más:** más motores, carga inicial, cambios de esquema, tipos ricos, transformaciones, métricas, conmutación por error y años de uso real. GO Observador no tiene nada de eso.
- **En §4 los eventos no eran equivalentes** (720 bytes contra 354). Lo corrige §4 bis.
- **El retraso máximo es peor en el nuestro** (33–48 ms contra 18–32 ms).
- **La ventana de 32 KB** se probó con red local. Con una red lenta entre la BD y el observador reduciría la velocidad: debe adaptarse a la latencia.
- Tablas sencillas, sin TLS, un nodo de Kafka y tres corridas por caso.

## 6. Incidentes de la medición

- **Defecto propio corregido.** Al morir a mitad de una transacción grande, nuestro lector dejaba hasta 450 560 repetidos en Kafka (Flink los eliminaba). Ahora guarda también la posición dentro de la transacción. La prueba `caida_grande` lo cubre.
- **Mediciones descartadas y repetidas** para ambos: tabla de carga de 29 GB que frenaba la BD y un medidor que contaba filas de calentamiento. Regla común: no vale una corrida de retraso que no alcance el ritmo pedido (±20 %); se descartó una por sistema.
- **Debezium no perdió datos.** En algunas caídas tardó más que nuestra espera, porque Kafka Connect aguarda hasta 5 minutos antes de reasignar una tarea (`scheduled.rebalance.max.delay.ms`). Con ese valor en 0 se repitió 8 veces: 0 perdidos.
- Durante las pruebas se ajustó nuestro lector; los criterios del §2 no cambiaron. Los ajustes de Debezium probados están en `comparacion/variantes/`.

## 7. Reproducir

```bash
cd labs/go-observador && mvn -q package
bash comparacion/comparar.sh subir
bash comparacion/comparar.sh formal      # cerca de una hora, en serie a propósito
bash comparacion/comparar.sh equivalente # §4 bis, unos 40 minutos en un equipo libre
bash comparacion/comparar.sh bajar
```

## 8. Decisión

- **Propuesta de la IA (A2): GO**, limitado a PostgreSQL y a cambios en continuo.
- **Decisión:** ✅ **GO** · **Decisor (A0):** Jonathan Franchesco Torres Baca · **Fecha:** 2026-12-29
- **Antes de construir (BOX 2):** el CDC como producto **no está en la línea base de alcance**, que solo incluye el DAM (`RF-G3-06`). Requiere control de cambios.
- **Siguiente incógnita:** carga inicial y cambios de esquema sin detener la BD, donde Debezium hoy nos supera.
