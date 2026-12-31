# Laboratorio `oracle-hardening` — cierre de Oracle (TLS, DAM, pooling)

Recetas **config-as-code** para las piezas de Oracle que son **pasos de DBA en el despliegue**
(no código de GO): TLS por wallet (GO-19), Unified Auditing = DAM (GO-07) y DRCP (pooling, ADR-014).
Complementan lo ya construido en código: identidad (`PropagadorIdentidadOracle`) y la URL por motor.

| Pieza | Archivo | Estado (validado en Oracle 19c, 2026-12-14) |
| --- | --- | --- |
| **DRCP** (pooling servidor) | [`drcp.sql`](drcp.sql) | ✅ **verde**: `START_POOL`, conexión `(SERVER=POOLED)`, pool ACTIVE (maxsize 40) |
| **TLS/TCPS** por wallet | [`tls-wallet.sh`](tls-wallet.sh) | ◐ wallet (orapki) y **endpoint TCPS:2484 levantado**; handshake completo = registro PMON (DBA) |
| **Unified Auditing** (DAM) | [`unified-auditing.sql`](unified-auditing.sql) | ◐ política creada/activada; captura en el trail requiere **relink `uniaud_on`** (imagen en modo mixto) |

## Por qué son "config-as-code" y no código

Las tres dependen de la **configuración del servidor Oracle y su licenciamiento**, no del broker GO:

- **TLS por wallet**: el borde de GO ya elige `tcps://` (ver `BordeBd`, `ModoTransporte.TLS`); lo que
  falta es el **wallet + listener TCPS del servidor** y el truststore del cliente — despliegue del DBA.
- **Unified Auditing**: la identidad del usuario final ya es **atribuible** (client identifier,
  probado por `SYS_CONTEXT`); habilitar el *trail* en modo puro es un **relink** del binario Oracle.
- **DRCP/CMAN**: pooling del lado servidor, sujeto al **licenciamiento** del cliente.

Ver el dossier de cierre: `../../docs/gobierno/g1/cierre-oracle.md`.

> Solo laboratorio: certificados autofirmados, datos sintéticos, contraseñas de laboratorio.
