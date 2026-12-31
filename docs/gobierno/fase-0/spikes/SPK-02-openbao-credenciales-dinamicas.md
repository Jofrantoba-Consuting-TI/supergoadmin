# Bitácora · SPK-02 — Credenciales dinámicas con OpenBao (PostgreSQL)

| Campo | Valor |
| --- | --- |
| Spike | **SPK-02** (del registro) · Caja **BOX 3** · IA **A2** |
| Alcance de esta corrida | **Solo PostgreSQL** (desbloquea el slice **S2** de G1 · INC-01) |
| Caja de tiempo | 2 días |
| Reduce | fuga de credenciales **I1** · riesgo residual **RR-3** · habilita `ProveedorCredencial` (ADR-004/013) |
| Regla | `TEMPO MGT-05`: sin decisión **go/pivot/kill** registrada, no termina |

> **Alcance preciso.** Este spike valida la **emisión de la credencial del pool** `(empresa, rol)` como **credencial dinámica efímera**, sin secreto en la app. **No** valida la **identidad del usuario final** sobre la conexión (eso es `PropagadorIdentidad`, slice **S3**): aquí la credencial dinámica abre el pool; encima, S3 propaga al usuario con `SET ROLE`. No confundir las dos capas.

## 1. Hipótesis

> OpenBao emite **credenciales PostgreSQL dinámicas** (usuario/clave efímeros con *lease*), las **rota** y las **revoca**, de modo que el broker (Process) obtiene la credencial **solo cuando la necesita** y **nunca la persiste ni la expone** a la app.

## 2. Entorno (aislado, sin datos ni secretos reales)

- `docker compose` con **PostgreSQL** + **OpenBao** (perfil de laboratorio, red interna, sin puertos a Internet).
- Base y datos **sintéticos**. La credencial de *bootstrap* que OpenBao usa para administrar PostgreSQL se inyecta **por referencia** (`SECRETO_REF` / variable de entorno del laboratorio), **nunca** como literal en este documento ni en el repo.
- OpenBao con TLS; auditoría de OpenBao habilitada hacia un fichero del laboratorio.

## 3. Procedimiento

> **Automatizado:** hay un laboratorio reproducible en [`labs/spk-02-openbao-pg/`](../../../../labs/spk-02-openbao-pg/README.md) (`docker compose` + `run-spk-02.sh`) que ejecuta P1–P7 y resume PASS/FAIL. Los comandos de abajo son la referencia que ese script implementa. Los valores entre `<…>` son **placeholders**; las credenciales reales van por `SECRETO_REF` (en `.env`, ignorado por git).

```bash
# 3.1 Habilitar el motor de base de datos
bao secrets enable database

# 3.2 Configurar la conexión al PostgreSQL de laboratorio (credencial de bootstrap por referencia)
bao write database/config/pg-lab \
  plugin_name=postgresql-database-plugin \
  allowed_roles="rol-empresa-a" \
  connection_url="postgresql://{{username}}:{{password}}@pg-lab:5432/appdb?sslmode=require" \
  username="$BOOTSTRAP_USER" password="$BOOTSTRAP_PASS"      # inyectados del entorno, no literales

# 3.3 Rotar de inmediato la credencial de bootstrap (que ni el operador la conozca)
bao write -f database/rotate-root/pg-lab

# 3.4 Definir el rol dinámico (privilegio mínimo + caducidad)
bao write database/roles/rol-empresa-a \
  db_name=pg-lab \
  creation_statements="CREATE ROLE \"{{name}}\" LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}'; \
                       GRANT rol_app_lectura TO \"{{name}}\";" \
  revocation_statements="DROP ROLE IF EXISTS \"{{name}}\";" \
  default_ttl="15m" max_ttl="1h"

# 3.5 Emitir una credencial dinámica (lo que hará Process en S2)
bao read database/creds/rol-empresa-a      # -> username, password efímeros + lease_id + lease_duration
```

## 4. Pruebas de aceptación (qué se mide)

| # | Prueba | Esperado (go) | Resultado |
| :--: | --- | --- | :--: |
| P1 | **Emisión**: `creds/rol-empresa-a` | devuelve usuario/clave + `lease_id`; la credencial **conecta** a PostgreSQL | ✅ |
| P2 | **Caducidad**: esperar > TTL | la credencial **deja de autenticar** (rol caducó / revocado) | ✅ |
| P3 | **Renovación**: `bao lease renew <lease_id>` | extiende hasta `max_ttl`; no supera el máximo | ✅ |
| P4 | **Revocación**: `bao lease revoke <lease_id>` | el acceso se **corta** (p95 < 5 s) — mitiga I1 | ✅ |
| P5 | **Rotación de raíz**: `rotate-root` | los *leases* vigentes **siguen** válidos; la raíz cambia | ✅ |
| P6 | **Fail-closed**: detener OpenBao | **no** se emiten credenciales nuevas; el broker **deniega** (`GO-18`) | ✅ |
| P7 | **Latencia**: emisión bajo carga ligera | dentro del presupuesto del pool (no en el camino caliente por conexión) | ✅ |

## 5. Criterios de decisión

- **GO** — P1–P6 en verde (P7 aceptable): se adopta `ProveedorCredencial`=OpenBao para PostgreSQL; **DoR de S2 cumplido**.
- **PIVOT** — si P3/P5 degradan el pool o el TTL es demasiado grueso: pasar a **agente de credenciales con rotación programada** (ADR-004 opción b) manteniendo "sin secreto en la app".
- **KILL** — si no hay forma de emitir/rotar sin romper conexiones vivas: `ProveedorCredencial` queda con credencial **estática rotada** por el plano de control (peor, se documenta el porqué).

## 6. Resultado y evidencia

- **Fecha de corrida:** 2026-12-12 · **OpenBao** `openbao/openbao:2.2.0` · **PostgreSQL** `postgres:16-alpine` · Docker Engine 28.3.3.
- **Resultado:** **7 PASS / 0 FAIL** (`run-spk-02.sh`). P1 emisión+conexión ✅ · P2 caducidad (TTL 10s) ✅ · P3 renovación ✅ · P4 revocación (corte) ✅ · P5 rotación de raíz sin romper *leases* ✅ · P6 *fail-closed* ✅ · P7 latencia **1498 ms** (< 2000) ✅.
- **Observaciones:** la emisión incluye `CREATE ROLE` en PostgreSQL, de ahí los ~1.5 s en frío; en caliente (pool ya creado) **no está en el camino por petición**. Entorno aislado, datos sintéticos, `vaultadmin` rotado al arranque (nadie conoce su clave). Lab: [`labs/spk-02-openbao-pg/`](../../../../labs/spk-02-openbao-pg/README.md).

## 7. Decisión  *(acto humano A0 — `MGT-05`)*

| Campo | Valor |
| --- | --- |
| Decisión | ✅ **GO** |
| Fecha | 2026-12-12 |
| Decisor (rol ≠ autor) | Jonathan Franchesco Torres Baca |
| Aprendizaje / siguiente paso | OpenBao (motor `database`, plugin PostgreSQL) cumple emisión/rotación/revocación/*fail-closed*. Se adopta `ProveedorCredencial` = OpenBao para PostgreSQL. **DoR del slice S2 (INC-01) cumplido.** Mantener el `CREATE ROLE` fuera del camino por petición (pool reutilizado). MySQL/SQL Server (INC-03/04) y Oracle (SPK-03) en corridas separadas. |

> Al cerrar: copiar la decisión al **estado de `../spikes.md`** y, si es **GO**, marcar **DoR de S2** cumplido en `../../g1/inc-01-plan.md`. Los motores **MySQL / SQL Server / Oracle** se validan en corridas separadas (INC-03/04 y **SPK-03** para Oracle).

---
*Bitácora SPK-02 (PostgreSQL). Valida la emisión/rotación/revocación de credenciales dinámicas de pool con OpenBao, en entorno aislado y sin secretos reales. Asistido por IA (A2); la decisión go/pivot/kill es acto humano (rol ≠ autor).*
