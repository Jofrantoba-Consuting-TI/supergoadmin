#!/usr/bin/env bash
# =============================================================================
# SPK-02 · OpenBao credenciales dinamicas (PostgreSQL) — corrida automatizada.
# Ejecuta las pruebas P1..P7 de la bitacora y deja un resumen PASS/FAIL.
# Requisitos: docker (con compose v2) y python3 (o python) en el PATH.
# Entorno AISLADO y SINTETICO. Lee credenciales de laboratorio desde .env.
# =============================================================================
set -euo pipefail
cd "$(dirname "$0")"

# ---- Prerrequisitos ---------------------------------------------------------
command -v docker >/dev/null || { echo "ERROR: falta docker"; exit 1; }
docker info >/dev/null 2>&1 || { echo "ERROR: el motor de Docker no responde (abre Docker Desktop)"; exit 1; }
# Elige un Python que REALMENTE ejecute (evita el stub de Microsoft Store en Windows).
pick_python() {
  for c in python python3 py; do
    if command -v "$c" >/dev/null 2>&1 && "$c" -c "import json,sys" >/dev/null 2>&1; then
      command -v "$c"; return 0
    fi
  done
  return 1
}
PY="$(pick_python)" || { echo "ERROR: no hay un Python funcional (el 'python3' de Microsoft Store no sirve)"; exit 1; }
echo "usando Python: $PY"
[ -f .env ] || { echo "ERROR: copia .env.example a .env y ajusta los valores"; exit 1; }
set -a; . ./.env; set +a
: "${PG_SUPER_PASS:?}"; : "${PG_VAULT_ADMIN_PASS:?}"; : "${BAO_DEV_ROOT_TOKEN:?}"

DC="docker compose"
PASSN=0; FAILN=0; declare -a SUMMARY=()

ok()   { echo "  [PASS] $1"; PASSN=$((PASSN+1)); SUMMARY+=("PASS $1"); }
bad()  { echo "  [FAIL] $1"; FAILN=$((FAILN+1)); SUMMARY+=("FAIL $1"); }
step() { echo; echo "== $1 =="; }

# bao dentro del contenedor, autenticado con el token root -dev
bao() { $DC exec -T -e BAO_TOKEN="$BAO_DEV_ROOT_TOKEN" openbao bao "$@"; }
# login a PostgreSQL con (user,pass); devuelve 0 si la credencial autentica
pg_login() { $DC exec -T -e PGPASSWORD="$2" pg-lab \
  psql -h 127.0.0.1 -U "$1" -d appdb -tAc "$3" >/dev/null 2>&1; }
# psql como superusuario (setup)
pg_super() { $DC exec -T -e PGPASSWORD="$PG_SUPER_PASS" pg-lab \
  psql -h 127.0.0.1 -U postgres -d appdb -v ON_ERROR_STOP=1 "$@"; }
# extrae un campo (p.ej. data.username) de un JSON por stdin
json_get() { "$PY" -c 'import sys,json
d=json.load(sys.stdin)
for k in sys.argv[1].split("."): d=d[k]
print(d)' "$1"; }

# Lee UNA credencial dinamica y fija CRED_USER/CRED_PASS/CRED_LEASE (un solo read)
read_creds() {
  local j; j="$(bao read -format=json "database/creds/$1")"
  CRED_USER="$(printf '%s' "$j" | json_get data.username)"
  CRED_PASS="$(printf '%s' "$j" | json_get data.password)"
  CRED_LEASE="$(printf '%s' "$j" | json_get lease_id)"
}

# ---- 0. Levantar entorno ----------------------------------------------------
step "0. Levantar entorno (PostgreSQL + OpenBao)"
$DC up -d
echo "esperando salud de PostgreSQL..."
for _ in $(seq 1 20); do
  if pg_super -tAc "select 1" >/dev/null 2>&1; then break; fi; sleep 2
done
pg_super -tAc "select 1" >/dev/null || { echo "ERROR: PostgreSQL no respondio"; exit 1; }

# ---- 1. Bootstrap: rol que OpenBao administrara ----------------------------
step "1. Crear rol de bootstrap 'vaultadmin'"
pg_super <<SQL
DO \$\$
BEGIN
  IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='vaultadmin') THEN
    CREATE ROLE vaultadmin WITH LOGIN CREATEROLE PASSWORD '${PG_VAULT_ADMIN_PASS}';
  ELSE
    ALTER ROLE vaultadmin WITH LOGIN CREATEROLE PASSWORD '${PG_VAULT_ADMIN_PASS}';
  END IF;
END
\$\$;
GRANT rol_app_lectura TO vaultadmin WITH ADMIN OPTION;
SQL
echo "  vaultadmin listo"

# ---- 2. Configurar OpenBao --------------------------------------------------
step "2. Configurar motor database + rotar raiz + definir roles"
bao secrets enable -path=database database 2>/dev/null || echo "  (motor ya habilitado)"

CREATE_STMT="CREATE ROLE \"{{name}}\" WITH LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}'; GRANT rol_app_lectura TO \"{{name}}\";"
REVOKE_STMT="REVOKE rol_app_lectura FROM \"{{name}}\"; DROP ROLE IF EXISTS \"{{name}}\";"

bao write database/config/pg-lab \
  plugin_name=postgresql-database-plugin \
  allowed_roles="rol-empresa-a,rol-corto" \
  connection_url="postgresql://{{username}}:{{password}}@pg-lab:5432/appdb?sslmode=disable" \
  username="vaultadmin" password="${PG_VAULT_ADMIN_PASS}" >/dev/null

# P5 (rotar raiz): tras esto, la clave de bootstrap queda solo en poder de OpenBao
bao write -f database/rotate-root/pg-lab >/dev/null
echo "  raiz (vaultadmin) rotada"

bao write database/roles/rol-empresa-a db_name=pg-lab \
  creation_statements="$CREATE_STMT" revocation_statements="$REVOKE_STMT" \
  default_ttl=15m max_ttl=1h >/dev/null
bao write database/roles/rol-corto db_name=pg-lab \
  creation_statements="$CREATE_STMT" revocation_statements="$REVOKE_STMT" \
  default_ttl=10s max_ttl=20s >/dev/null
echo "  roles rol-empresa-a (15m) y rol-corto (10s) definidos"

# ---- P1. Emision + conexion -------------------------------------------------
step "P1. Emision de credencial dinamica y conexion"
read_creds rol-empresa-a
echo "  emitida: usuario=$CRED_USER lease=$CRED_LEASE"
if pg_login "$CRED_USER" "$CRED_PASS" "select count(*) from t_demo"; then
  ok "P1 emision+conexion"; else bad "P1 emision+conexion"; fi

# ---- P2. Caducidad ----------------------------------------------------------
step "P2. Caducidad (TTL 10s)"
read_creds rol-corto
EXP_USER="$CRED_USER"; EXP_PASS="$CRED_PASS"
pg_login "$EXP_USER" "$EXP_PASS" "select 1" && echo "  conecta recien emitida (ok)"
echo "  esperando 15s a que expire el lease..."; sleep 15
if pg_login "$EXP_USER" "$EXP_PASS" "select 1"; then
  bad "P2 caducidad (la credencial sigue autenticando)"
else ok "P2 caducidad (credencial expirada deja de autenticar)"; fi

# ---- P3. Renovacion ---------------------------------------------------------
step "P3. Renovacion de lease"
read_creds rol-empresa-a
if bao lease renew -increment=30m "$CRED_LEASE" >/dev/null 2>&1; then
  ok "P3 renovacion"; else bad "P3 renovacion"; fi

# ---- P4. Revocacion ---------------------------------------------------------
step "P4. Revocacion (corte de acceso)"
read_creds rol-empresa-a
REV_USER="$CRED_USER"; REV_PASS="$CRED_PASS"; REV_LEASE="$CRED_LEASE"
pg_login "$REV_USER" "$REV_PASS" "select 1" && echo "  conecta antes de revocar (ok)"
bao lease revoke "$REV_LEASE" >/dev/null 2>&1 || true
sleep 2
if pg_login "$REV_USER" "$REV_PASS" "select 1"; then
  bad "P4 revocacion (sigue autenticando)"
else ok "P4 revocacion (acceso cortado)"; fi

# ---- P5. Rotacion de raiz sin romper leases vigentes ------------------------
step "P5. Rotacion de raiz no afecta a leases vigentes"
read_creds rol-empresa-a
LIVE_USER="$CRED_USER"; LIVE_PASS="$CRED_PASS"
bao write -f database/rotate-root/pg-lab >/dev/null 2>&1 || true
sleep 1
A=0; B=0
pg_login "$LIVE_USER" "$LIVE_PASS" "select 1" && A=1   # lease anterior sigue valido
read_creds rol-empresa-a
pg_login "$CRED_USER" "$CRED_PASS" "select 1" && B=1    # se siguen emitiendo nuevas
if [ "$A" = 1 ] && [ "$B" = 1 ]; then
  ok "P5 rotacion de raiz (lease previo vive y se emiten nuevas)"
else bad "P5 rotacion de raiz (A=$A nuevas=$B)"; fi

# ---- P7. Latencia de emision (antes de apagar OpenBao) ----------------------
step "P7. Latencia de emision"
T0=$(date +%s%3N); read_creds rol-empresa-a; T1=$(date +%s%3N)
MS=$((T1 - T0)); echo "  emision en ${MS} ms"
if [ "$MS" -lt 2000 ]; then ok "P7 latencia (${MS} ms < 2000)"; else bad "P7 latencia (${MS} ms)"; fi

# ---- P6. Fail-closed (ULTIMO: el modo -dev pierde el estado al parar) --------
step "P6. Fail-closed (OpenBao caido -> no se emiten credenciales)"
$DC stop openbao >/dev/null
sleep 2
if bao read -format=json database/creds/rol-empresa-a >/dev/null 2>&1; then
  bad "P6 fail-closed (emitio con OpenBao caido)"
else ok "P6 fail-closed (sin OpenBao no hay credencial nueva)"; fi

# ---- Resumen ----------------------------------------------------------------
step "Resumen"
for line in "${SUMMARY[@]}"; do echo "  $line"; done
echo; echo "  TOTAL: ${PASSN} PASS / ${FAILN} FAIL"
echo
echo "  Nota: OpenBao quedo detenido tras P6 (modo -dev, estado en memoria)."
echo "  Limpieza:  $DC down -v"
echo "  Copia este resumen a la bitacora (seccion 6) y registra la decision (seccion 7)."
[ "$FAILN" -eq 0 ] || exit 1
