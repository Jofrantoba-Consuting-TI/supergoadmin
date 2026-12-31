# SPK-10 · Recuperación de huecos del log

| Campo | Valor |
| --- | --- |
| Pregunta | Si la BD descartó log que el CDC no llegó a leer, ¿se pueden recuperar las operaciones originales con su usuario? |
| Alcance | PostgreSQL 18. Laboratorio aislado `labs/go-observador` |
| Origen | ADR-020, pendiente 2 · CR-004, `RF-CDC-04` y `AC-CDC-03` |
| Nivel de IA | A2 (IA redacta; humano decide) |

## 1. Criterios, fijados antes de medir

| Id | Criterio |
| --- | --- |
| H1 | Un hueco provocado con carga se recupera completo: 0 perdidas, 0 duplicadas y 0 mal atribuidas |
| H2 | Se recuperan las operaciones originales (posición, transacción, orden y usuario), no solo el estado final |
| H3 | Si el proceso de recuperación muere a la mitad, al repetirlo el resultado es el mismo |
| H4 | La captura en curso no se detiene mientras se recupera |
| H5 | Si el respaldo no alcanza para cubrir el hueco, se rechaza: nunca se declara recuperado lo que no lo está |

## 2. Cómo funciona

```mermaid
sequenceDiagram
  participant P as BD principal
  participant A as Log archivado y respaldo
  participant R as Instancia de rescate
  participant C as Recuperador
  participant F as Flink
  P->>A: respaldo y log, de forma continua
  Note over P: el lector se atrasa y la BD descarta log
  P-->>F: HUECO (desde, hasta): alerta
  A->>R: restaura un respaldo anterior al hueco
  C->>R: abre un slot y lee solo el rango perdido
  C->>F: operaciones originales, con el usuario que GO registró
  Note over F: misma identidad que tendrían en vivo:<br/>una repetición no duplica
  C->>F: hueco recuperado
```

- **No toca la BD principal:** todo se lee de una copia restaurada, mientras la captura en vivo continúa.
- **El avance se guarda junto con los datos.** Si el recuperador muere, otro sigue desde ahí.
- **El usuario** sale de los eventos de GO guardados en Kafka. Se elige el más cercano en hora, porque la BD reutiliza los números de transacción.

## 3. Resultado (2026-12-29)

| Criterio | Resultado | |
| --- | --- | :-: |
| H1 | 4 093 movimientos dentro del hueco, todos recuperados: 0 perdidas, 0 duplicadas y 0 mal atribuidas | ✅ |
| H2 | Cada cambio enlaza con el anterior, y todos los de GO conservan su usuario | ✅ |
| H3 | Muerto tras su primer avance; otra ejecución, sobre otra instancia, copió las 3 350 transacciones restantes | ✅ |
| H4 | La aplicación siguió escribiendo y la captura leyendo durante toda la recuperación | ✅ |
| H5 | Con un respaldo posterior al hueco responde `NO RECUPERADO` y el hueco sigue pendiente | ✅ |

El escenario completo se corrió dos veces. En la primera, los datos quedaron completos, pero la carga terminó antes y la muerte llegó tarde; se ajustó la prueba y la tabla usa la segunda.

**Hallazgos**

- **Marca tras el respaldo:** el lector necesita una marca en el log (`pg_log_standby_snapshot()`) justo después de cada respaldo. Sin ella puede empezar tarde y no cubrir el hueco.
- **Ritmo:** si la instancia de rescate se adelanta a la lectura, una limpieza del catálogo invalida el slot. El recuperador la pausa y la reanuda. La prueba incluye esa limpieza a propósito.

## 4. Límites

- **Exige archivar el log y conservar respaldos** de cada BD. Sin eso solo se recupera el estado final, volviendo a cargar la tabla ([SPK-11](SPK-11-carga-inicial-y-esquema.md)), no el historial.
- Los eventos de GO deben conservarse en Kafka más tiempo que el que tarde la recuperación. Si no, esas operaciones quedan `SIN_GO`.
- **La instancia de rescate se arranca a mano** y en el laboratorio no usa OpenBao. Contiene una copia completa de la BD: necesita el mismo control de acceso.
- **Sin probar:** cambios de esquema dentro del hueco, huecos grandes, respaldos de varias horas y otros motores.

## 5. Reproducir

```bash
mvn -q package && bash lab.sh subir && bash lab.sh base
bash lab.sh recupera         # unos 5 minutos
bash lab.sh bajar
```

## 6. Decisión *(acto humano A0 — `MGT-05`)*

- **Propuesta de la IA:** GO para PostgreSQL.
- **Decisión:** ✅ **GO**, solo PostgreSQL · **Decisor (A0):** Jonathan Franchesco Torres Baca · **Fecha:** 2026-12-29
