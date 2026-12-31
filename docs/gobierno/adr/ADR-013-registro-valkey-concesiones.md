# ADR-013 · Registro distribuido (Valkey) y modelo de concesiones

| Campo | Valor |
| --- | --- |
| Estado | **Propuesta** (Fase 0 · G2) — pendiente de revisión ARQ + SEG (C-3) |
| Fecha | 2026-12-12 |
| Decisores | Arquitectura + Seguridad |
| Nivel de IA | A2 (IA redacta; humano decide y certifica) |
| Relacionado | GO-SPEC v0.1 §4–§5 · [D2](../diseno/D2-modelo-datos.md) · STRIDE · TO-BE §5 |

## Contexto

El AS-IS guardaba el estado de conexión en la **RAM de un solo nodo** (`CV1`, hallazgo **H-08**): sin alta disponibilidad, con sesiones pegajosas y re-login en cascada. Se necesita un **estado distribuido y efímero** para que los nodos sean **sin estado**, con **revocación en segundos** y **cupos globales**. Una **conexión viva no es serializable** (socket + sesión del motor atados al proceso): solo puede compartirse la **capacidad de obtener** una conexión (descriptor + autorización), no la conexión.

## Decisión

Adoptar **Valkey** como **registro distribuido** del plano de control, detrás del puerto `RegistroConcesion` (abstracción sobre RESP, proveedor intercambiable).

| Qué se guarda | Cómo |
| --- | --- |
| **Concesión** | cifrada **AES-256-GCM + AAD**, bajo llave `go:{e}:grant:<HMAC(token)>` (el token nunca es la llave, `GO-01`) |
| **Estado de empresa** | `go:{e}:estado` (solo escribe el plano de control) |
| **Descriptor (cache)** | cifrado, TTL corto |
| **Cupos** | semáforo con permisos expirables (cupo global del clúster) |
| **Eventos** | Stream `go:eventos` (revocaciones/rotaciones), HMAC |
| **NO se guarda** | conexiones vivas ni secretos en claro |

| Operación | Decisión |
| --- | --- |
| Renovación por inactividad | `GETEX` atómico; expiración absoluta **dentro** de la concesión cifrada |
| Instancia de concesiones | **sin persistencia** (`save ""`, `appendonly no`), `maxmemory-policy noeviction` |
| Transporte y acceso | **TLS/mTLS** + **ACL por servicio**; usuario `default` deshabilitado |
| Alta disponibilidad | **Sentinel** (volumen moderado) o **Cluster** (escala), multi-zona |
| Consistencia | `WAIT` a réplicas en operaciones críticas (p. ej. revocación) + doble canal (estado + evento) |
| Latencia | **caché local** 5–30 s invalidada por eventos (la mayoría de peticiones no tocan Valkey) |
| Caída | **fail-closed** para nuevos logins; sesiones vivas con caché de gracia (TTL) |

## Consecuencias

**Positivas:** alta disponibilidad y **escala horizontal** (nodos sin estado); **revocación p95 < 5 s**; **cupos globales**; cierra H-08. Un volcado de Valkey **no** revela tokens ni secretos (solo cifrado + índices ciegos) → mitiga I2.

**Negativas / costos:** la replicación es **asíncrona** (una conmutación puede perder escrituras recientes, p. ej. una revocación) → se mitiga con `WAIT`, doble canal y TTL corto de caché; **otra dependencia** que operar y asegurar; riesgo de "nuevo archivo en texto plano" **si** se guardara algo sin cifrar (prohibido por diseño).

## Alternativas consideradas

| Alternativa | Por qué no |
| --- | --- |
| **Redis** (Redis Inc.) | Licencia **RSALv2/SSPLv1** (Redis 8 añadió AGPLv3): fricción para distribuir embebido u ofrecer como servicio |
| Hazelcast / Infinispan | *Data grid* embebido en JVM; no encaja con el SDK .NET ni con sidecar/gateway C# |
| etcd | Consistencia fuerte para estado pequeño (p. ej. estado de empresas), **no** para sesiones masivas |
| Tabla relacional con expiración | Máxima simplicidad pero más latencia; no da Pub/Sub ni semáforos nativos |

**Elegido Valkey** (Linux Foundation, **BSD-3-Clause**, *fork* de Redis 7.2, compatible con protocolo y clientes); servicio gestionado en la nube, Valkey on-premise.

## Cumplimiento

Satisface `GO-01/02/03` y `GO-18` (estado distribuido, *fail-closed*); mitiga **H-08, I2, D1**. Verificación: revocación en clúster de 3 nodos (**AC-G1-05**).

---
*ADR-013 (propuesta). Valkey como registro distribuido cifrado de concesiones/descriptores/estado/cupos/eventos; nunca conexiones vivas ni secretos en claro. Asistido por IA (A2); lo deciden ARQ y SEG (rol ≠ autor).*
