#!/usr/bin/env bash
# Configura el motor "database" de OpenBao para emitir CREDENCIALES DINÁMICAS de Oracle
# (GO-15) que GO consume SIN cambios en el adaptador (ProveedorCredencialOpenBao es agnóstico).
#
# PRERREQUISITO (ops): el plugin Oracle NO viene en el core de OpenBao/Vault (por el Oracle
# Instant Client y el licenciamiento). Hay que registrarlo ANTES:
#   1) Construir/obtener el binario vault-plugin-database-oracle (requiere Instant Client).
#   2) Dejarlo en el plugin_directory de OpenBao y registrarlo:
#        bao plugin register -sha256=<sha> database oracle-database-plugin
#   Pon la ruta del binario en ORACLE_PLUGIN (opcional); si está, este script intenta registrarlo.
#
# Los creation/revocation statements de abajo están VALIDADOS contra Oracle 19c
# (doctorkirk/oracle-19c): crean un usuario dinámico con rol de solo lectura, propagan identidad
# por client identifier y revocan con DROP USER. Solo laboratorio.
set -euo pipefail
cd "$(dirname "$0")"

: "${BAO_ADDR:?exporta BAO_ADDR, p.ej. http://127.0.0.1:8200}"
: "${BAO_TOKEN:?exporta BAO_TOKEN (token root de laboratorio)}"
ORA_HOST="${ORA_HOST:-oracle}"            # alias de red del contenedor Oracle
ORA_PORT="${ORA_PORT:-1521}"
ORA_SERVICE="${ORA_SERVICE:-ORCLCDB}"     # servicio registrado por la imagen (ver lsnrctl status)
ORA_ADMIN_USER="${ORA_ADMIN_USER:-system}"
: "${ORA_ADMIN_PASS:?exporta ORA_ADMIN_PASS (admin de Oracle, laboratorio)}"
ROL="${ROL:-rol-empresa-a}"
export BAO_ADDR BAO_TOKEN

# 0) Registrar el plugin externo si se proporcionó el binario (si no, debe estar ya registrado).
if [ -n "${ORACLE_PLUGIN:-}" ] && [ -f "$ORACLE_PLUGIN" ]; then
  SHA=$(sha256sum "$ORACLE_PLUGIN" | awk '{print $1}')
  bao plugin register -sha256="$SHA" database oracle-database-plugin || true
fi

# 1) Habilitar el motor database (idempotente).
bao secrets enable database 2>/dev/null || true

# 2) Conexión al Oracle del tenant (el admin NUNCA se expone a la app; solo lo usa OpenBao).
bao write database/config/oracle \
  plugin_name=oracle-database-plugin \
  allowed_roles="$ROL" \
  connection_url="{{username}}/{{password}}@//$ORA_HOST:$ORA_PORT/$ORA_SERVICE" \
  username="$ORA_ADMIN_USER" \
  password="$ORA_ADMIN_PASS"

# 3) Rol: statements VALIDADOS en Oracle 19c. Usuario dinámico efímero con rol de solo lectura.
bao write "database/roles/$ROL" \
  db_name=oracle \
  creation_statements='CREATE USER {{username}} IDENTIFIED BY "{{password}}"; GRANT CREATE SESSION TO {{username}}; GRANT rol_app_lectura TO {{username}};' \
  revocation_statements='REVOKE rol_app_lectura FROM {{username}}; DROP USER {{username}};' \
  default_ttl="15m" max_ttl="1h"

echo "OK · GO pide la credencial dinámica en: database/creds/$ROL"
echo "    (Descriptor.secretoRef = openbao:database/creds/$ROL · servicio $ORA_SERVICE)"
