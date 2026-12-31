# ADR-021 · **Gobierno de accesos**: identidad de la aplicación, concesión aprobada y política guardada

| Campo | Valor |
| --- | --- |
| Estado | **Propuesta** (construida y probada en Java y .NET) |
| Fecha | 2026-12-31 |
| Decisores | Arquitectura + Seguridad |
| Nivel de IA | A2 (IA redacta; humano decide y certifica) |
| Origen | Hallazgo P0-03 de la auditoría externa y su especificación "GO Access Governance v0.1" |
| Relacionado | [ADR-013 Valkey](ADR-013-registro-valkey-concesiones.md) · [ADR-016 OpenBao](ADR-016-gestor-secretos-openbao.md) · módulo [`go-gobierno`](../../../modules/go-gobierno/README.md) |

## Contexto

GO comprobaba al usuario, pero no a la aplicación. Una que copiara la configuración de otra abría su base si el usuario tenía el rol; se reprodujo en Java y .NET. Además, la política de roles solo existía en la memoria de cada aplicación, y nadie aprobaba los accesos.

## Decisión

| # | Tema | Decisión | Motivo |
| :-: | --- | --- | --- |
| 1 | Dónde se decide | En un **servicio aparte**, `go-gobierno` | Una regla que se aplica dentro de la aplicación la puede quitar la aplicación |
| 2 | Identidad | **mTLS** con una identidad SPIFFE en el certificado | No viaja ningún secreto; sirve con cualquier CA |
| 3 | Qué se pide | Un **servicio**, no una base | La base puede cambiar por empresa y entorno sin tocar la aplicación |
| 4 | Modelo | Tablas con **nombres** como clave, sobre las de pools que ya existían | Ida y vuelta exacta con YAML, y una sola definición de bases |
| 5 | YAML | `spec` se importa; `status` solo se restaura en una base vacía | Un archivo no puede aprobarse a sí mismo |
| 6 | Aprobación | Aprobador ≠ quien pide ≠ quien registró la identidad | Separación de funciones, también con restricciones en la base |
| 7 | Cambio de destino | Suspende de hecho la concesión hasta aprobarla otra vez | Quien administra bases no debe poder desviar un acceso aprobado |
| 8 | Políticas | Versiones que no cambian. Recortar rige ya; ampliar exige aprobar la concesión de nuevo | Nadie recibe más de lo que se aprobó |
| 9 | Sin plano de control | Lo autorizado sirve **60 s** y no se extiende | Tolera un reinicio sin dejar una revocación pendiente mucho tiempo |
| 10 | Procesos por lotes | Concesión propia, de tipo `machine` | Una concesión para usuarios no sirve para prescindir del usuario |
| 11 | Quién emite los certificados | **OpenBao PKI**: una intermedia por entorno y un rol por componente. SPIRE queda como opción | Ya está en el producto; no agrega otra plataforma |
| 12 | Entrada a OpenBao | Con **el mismo certificado**, sin token fijo | Cada aplicación obtiene solo sus credenciales, aunque evite a GO |
| 13 | Quién entrega las credenciales de BD | **`go-gobierno`**, que es el único con permiso en OpenBao para pedirlas. Pedirlas directo queda como opción | Sin concesión no hay credencial, y al quitarla se borra el usuario aunque no se use el SDK |
| 14 | Token fijo de OpenBao | Prohibido en `construirParaProduccion()` | Quien lo copia obtiene lo mismo que la aplicación |
| 15 | OpenBao de producción | Tres nodos con disco, raíz sin red, claves 3 de 5 y **sin token raíz** | Ninguna persona ni máquina sola lo detiene o lo controla |
| 16 | Administrar OpenBao y aprobar accesos | **Personas distintas**; el servicio rechaza a quien tenga ambos roles | Quien fabrica identidades no debe poder darles acceso |
| 17 | Claves antiguas | Se bloquean y se cortan, no se borran; siempre por orden de una persona | Reversible si faltaba un proceso |

## Diferencias con la especificación

- **Un módulo nuevo** en vez de repartirlo entre los seis existentes: así las aplicaciones no llevan código de administración.
- `policy_permission` es una lista dentro de la versión, no una tabla.
- El estado "vencida" se deduce de la fecha; no se guarda.
- **No se modelaron** los permisos por tabla o esquema ni el grupo de cupo.
- El servicio existe solo en Java. La paridad se exige a los SDK, que son lo que usan las aplicaciones.

## Alternativas descartadas

| Alternativa | Por qué no |
| --- | --- |
| Nombre de aplicación en la configuración | Es justo lo que se copia |
| Clave o token por aplicación | Otro secreto que guardar, rotar y que se puede copiar |
| Que el SDK lea las tablas de gobierno | Toda aplicación vería las concesiones ajenas, y la regla volvería a estar dentro de ella |
| Intermediario (sidecar o gateway) por el que pase todo el SQL | Es lo único que impide usar una credencial sin GO, pero agrega un salto y otro servicio crítico. Queda para una etapa posterior |
| Preguntar en cada sentencia | Una ida a la red por operación; se prefirió renovar en segundo plano |

## Pendiente

1. **Instalar OpenBao en tres máquinas reales** con la [guía](../../../modules/go-gobierno/openbao/produccion/README.md): el clúster se probó en un solo equipo. Falta decidir la apertura automática (HSM o KMS).
2. Probar varias instancias de `go-gobierno`.
3. Comprobar que los permisos del motor coinciden con el perfil aprobado.
4. Consola de administración y auditoría encadenada.

## Criterio de cierre

Pasa a **Aceptada** cuando ARQ y SEG la refrenden (rol ≠ autor) y el pendiente 1 tenga fecha.

SPIRE aporta algo que OpenBao no: comprobar el proceso y la máquina antes del **primer** certificado. Aquí eso depende de un secreto de un solo uso que entrega el despliegue.

---
*ADR-021 (propuesta). Asistido por IA (A2); lo deciden ARQ/SEG (rol ≠ autor).*
