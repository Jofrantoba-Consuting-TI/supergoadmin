# Laboratorio `openbao-oracle` — credenciales dinámicas de Oracle (GO-15)

Configura el **motor `database` de OpenBao** para emitir **credenciales dinámicas y efímeras**
de Oracle (usuario/clave con *lease* y TTL) que GO consume **sin credenciales en el artefacto**.
Cierra, para Oracle, la pieza de credenciales dinámicas de [ADR-014](../../docs/gobierno/adr/ADR-014-estrategia-oracle.md).

## Lo que NO hay que tocar: el adaptador

`ProveedorCredencialOpenBao` es **agnóstico al motor**: hace `GET /v1/database/creds/<rol>` y lee
`data.username` / `data.password` / `lease_*` — idéntico para PostgreSQL, MySQL u **Oracle**. Por
eso **no cambia una sola línea de código**; lo específico de Oracle es la **configuración del motor**
(este lab) y el adaptador de **identidad** (`PropagadorIdentidadOracle`, ya construido).

## Prerrequisito de ops: el plugin Oracle es externo

A diferencia de PostgreSQL/MySQL, el **`oracle-database-plugin` NO viene en el core** de OpenBao/Vault
(requiere el **Oracle Instant Client** y tiene implicaciones de licenciamiento). Verificado en
`openbao/openbao:2.2.0`: el catálogo trae `postgresql`, `mysql(+variantes)`, `cassandra`, `influxdb`
— **no `oracle`**. Antes de correr este lab, ops debe:

1. Construir/obtener el binario `vault-plugin-database-oracle` (con Instant Client).
2. Colocarlo en el `plugin_directory` de OpenBao y registrarlo:
   `bao plugin register -sha256=<sha> database oracle-database-plugin`.

(`run-openbao-oracle.sh` lo registra por ti si le pasas `ORACLE_PLUGIN=<ruta-al-binario>`.)

## Evidencia (validado contra Oracle 19c real, 2026-12-14)

Los `creation_statements` / `revocation_statements` de este lab se probaron **en vivo** contra
`doctorkirk/oracle-19c` (servicio `ORCLCDB`), vía `sqlplus`:

- Crear usuario dinámico (`CREATE USER … ; GRANT CREATE SESSION ; GRANT rol_app_lectura`) → el
  usuario conecta y es **≠ admin** (`USER = GO_DYN_1`).
- Sobre ese usuario, la identidad del usuario final se propaga por *client identifier* y se lee con
  `SYS_CONTEXT('USERENV','CLIENT_IDENTIFIER')`.
- Lee `t_demo` por el **rol** (con el sinónimo público de `sql/init-oracle.sql`) → `filas=1`.
- Revocar (`REVOKE … ; DROP USER …`) → el usuario dinámico **ya no conecta** (`ORA-01017`).

## Uso

```bash
cp .env.example .env            # valores de laboratorio
# 1) BD del tenant: carga sql/init-oracle.sql en el Oracle (rol + tabla + sinónimo).
# 2) OpenBao con el plugin oracle registrado (ver prerrequisito).
set -a; . ./.env; set +a
BAO_ADDR=$BAO_ADDR BAO_TOKEN=$BAO_TOKEN ORA_ADMIN_PASS=$ORA_ADMIN_PASS ./run-openbao-oracle.sh
```

GO pide entonces la credencial en `database/creds/rol-empresa-a` con
`Descriptor.secretoRef = openbao:database/creds/rol-empresa-a` y `motor = ORACLE`, `baseDatos = ORCLCDB`.

## Estado

| Pieza | Estado |
| --- | --- |
| Adaptador `ProveedorCredencialOpenBao` (agnóstico) | ✅ sin cambios |
| `PropagadorIdentidadOracle` (identidad, GO-09) | ✅ E2E verde en Oracle 19c |
| SQL de creación/revocación del usuario dinámico | ✅ validado en Oracle 19c |
| Config-as-code del motor Oracle de OpenBao | ✅ este lab |
| **E2E vivo con OpenBao** | ⏳ **gated**: requiere el plugin externo (ops) |

> Solo laboratorio: OpenBao `-dev`, datos sintéticos, credenciales por `.env` (gitignored).
