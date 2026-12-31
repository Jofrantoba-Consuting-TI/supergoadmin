# SPK-09 · Atribución con autocommit

| Campo | Valor |
| --- | --- |
| Pregunta | ¿Puede GO saber qué usuario hizo un cambio cuando la aplicación usa autocommit, sin una ida y vuelta adicional? |
| Alcance | PostgreSQL 18, Java (pgjdbc). Laboratorio aislado `labs/go-observador` |
| Origen | ADR-020, pendiente 1 · CR-004, `RF-CDC-02` y `AC-CDC-02` |
| Nivel de IA | A2 (IA redacta; humano decide) |

## 1. Criterios, fijados antes de medir

| Id | Criterio |
| --- | --- |
| A1 | Con carga y con la muerte del lector: 0 cambios de GO sin usuario, 0 atribuidos a otra persona, 0 perdidos y 0 duplicados |
| A2 | La aplicación recibe las mismas respuestas que sin GO en cada forma habitual de escribir por JDBC |
| A3 | El número de transacción coincide con el que PostgreSQL guarda en la fila (`xmin`) |
| A4 | Costo: menor que abrir una transacción por sentencia. Se compara, además, con la meta propuesta de menos de 1 % en p99 |

## 2. Cómo funciona

```mermaid
sequenceDiagram
  participant A as Aplicación
  participant G as GO
  participant P as PostgreSQL
  A->>G: insert … (autocommit)
  G->>P: un solo envío: insert … + consulta del número
  Note over P: ambas forman una transacción y se confirma al final
  P-->>G: resultado + número de transacción
  G-->>A: solo su resultado
  G-)G: evento {número, usuario} a la cola
```

PostgreSQL confirma cada **envío** como una transacción, no cada sentencia. Por eso la consulta agregada ve el mismo número y no cuesta otro viaje.

| Situación | Qué hace GO |
| --- | --- |
| `insert`, `update`, `delete`, `merge`, `with`, `truncate`, `call`, `do` | Agrega la consulta en el mismo envío |
| Lotes (`executeBatch`) y casos ambiguos de claves generadas | Abre una transacción breve: una ida y vuelta más, y el lote pasa a ser todo o nada |
| `begin` y `commit` escritos en SQL | Espera al `commit`; olvida lo deshecho |
| `setAutoCommit(true)` con cambios pendientes | Registra la transacción que JDBC confirma |
| `vacuum`, DDL y lecturas | No los toca |

## 3. Resultado (2026-12-29)

| Criterio | Resultado | |
| --- | --- | :-: |
| A1 | 28 973 transacciones atribuidas entre autocommit y explícitas; 0 sin usuario, 0 ajenas, 0 perdidas, 0 duplicadas, con el lector muerto a mitad de carga | ✅ |
| A2 y A3 | 64 comprobaciones superadas: 9 formas de escribir con dos técnicas, y casos límite | ✅ |
| A4 | Con 1 ms de red, mucho menor que abrir una transacción. En el mismo equipo y esperando al disco, **sin diferencia clara** | ✅ parcial |
| Meta de menos de 1 % en p99 | **No se cumple** | ❌ |

Costo adicional por inserción (mediana de 5 rondas; las variantes se alternan operación por operación):

| Red | Espera al disco | Sin GO p50 | GO, mismo envío: p50 · p99 | GO, abriendo transacción: p50 · p99 |
| --- | :-: | --: | --: | --: |
| 1 ms | Sí | 1,815 ms | **+0,8 %** · +11,2 % (0,5 a 16,7) | +76 % · +53 % |
| 1 ms | No | 1,408 ms | **+2,1 %** · +3,2 % | +103 % · +93 % |
| Mismo equipo | Sí | 0,896 ms | +1,3 % · +5,3 % (0,2 a 6,8) | +0,7 % · +3,0 % |
| Mismo equipo | No | 0,074 ms | +20 % · +13,5 % | +181 % · +131 % |

En tiempo son **unos 15 a 30 µs por operación** en p50. Capturar también las lecturas agrega 6 a 11 µs a cada una.

## 4. Límites

- **`select` que llama a una función que escribe:** queda `SIN_GO`, salvo que se capturen las lecturas. Es una decisión pendiente, porque `SIN_GO` alimenta alertas del DAM.
- **Procedimiento con `commit` interno:** solo se atribuye su último tramo.
- **Sin cubrir:** `CallableStatement`, `COPY` y el uso directo de la conexión del driver (`unwrap`).
- **Eventos canónicos:** con autocommit, una operación de negocio se reparte en varias transacciones. El traductor de pagos exige que estén juntas y emitiría `TRADUCCION_INCOMPLETA`. La auditoría no se ve afectada.
- **Muerte de la aplicación** antes de enviar el evento: sigue pendiente (ADR-020, pendiente 3).
- **Sin probar:** .NET, otros motores, otras versiones de PostgreSQL, ORM reales y pools externos como PgBouncer.
- Un solo equipo; el retardo de red es simulado.

**Hallazgo corregido en el laboratorio:** el envoltorio anterior no anotaba el SQL ejecutado con `Statement` y perdía la transacción confirmada por `setAutoCommit(true)`.

## 5. Reproducir

```bash
mvn -q package && bash lab.sh subir && bash lab.sh base
bash lab.sh autocommit       # casos y carga con la muerte del lector
bash lab.sh latencia_auto    # costo
bash lab.sh bajar
```

## 6. Decisión *(acto humano A0 — `MGT-05`)*

- **Propuesta de la IA:** GO para PostgreSQL y Java; repetir en .NET antes de llevarlo al SDK.
- **Decisión:** ✅ **GO** · **Decisor (A0):** Jonathan Franchesco Torres Baca · **Fecha:** 2026-12-29
