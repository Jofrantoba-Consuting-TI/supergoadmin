# Se usa con "source" desde lab.sh y comparar.sh. Prepara OpenBao: nadie escribe usuarios ni claves de BD.
# Los testigos quedan en secretos/ (fuera de git) y se borran con "bajar".
SECRETOS="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/secretos"
azar() { od -An -N24 -tx1 /dev/urandom | tr -d ' \n'; }
boveda_testigos() { # deja los testigos como ARCHIVOS antes de levantar: si faltan, docker crea directorios al montarlos
  mkdir -p "$SECRETOS"; [ -s "$SECRETOS/raiz" ] || azar > "$SECRETOS/raiz"
  for t in observador control cargador; do
    [ -d "$SECRETOS/$t" ] && rm -rf "${SECRETOS:?}/$t"   # resto de una corrida que monto sin el archivo
    [ -f "$SECRETOS/$t" ] || : > "$SECRETOS/$t"
  done
  export BAO_RAIZ; BAO_RAIZ=$(cat "$SECRETOS/raiz"); }
boveda_testigos   # "bajar" borra secretos/: cada "subir" vuelve a llamarla

boveda() { docker exec -i -e BAO_ADDR=http://127.0.0.1:8200 -e BAO_TOKEN="$BAO_RAIZ" "$BOVEDA" bao "$@"; }
boveda_lista() { # testigos con permiso minimo para cada plano
  for _ in $(seq 60); do boveda status >/dev/null 2>&1 && break; sleep 0.5; done
  boveda secrets enable database >/dev/null
  local revoca='path "sys/leases/revoke" { capabilities = ["update"] }'
  printf '%s\n' 'path "database/creds/cdc-*" { capabilities = ["read"] }' 'path "database/creds/plano-datos" { capabilities = ["read"] }' "$revoca" | boveda policy write observador - >/dev/null
  printf '%s\n' 'path "database/creds/plano-control" { capabilities = ["read"] }' | boveda policy write control - >/dev/null
  printf '%s\n' 'path "database/creds/carga-*" { capabilities = ["read"] }' 'path "database/creds/plano-*" { capabilities = ["read"] }' 'path "database/creds/plano-control" { capabilities = ["deny"] }' "$revoca" | boveda policy write cargador - >/dev/null
  for t in observador control cargador; do boveda token create -policy=$t -no-default-policy -ttl=24h -field=token > "$SECRETOS/$t"; done; }
boveda_bd() { # $1 contenedor, $2 host, $3 base: OpenBao administra la BD con una clave que rota y nadie mas conoce
  local clave; clave=$(azar)
  docker exec -i "$1" psql -q -h 127.0.0.1 -U postgres -d "$3" <<<"alter role vaultadmin password '$clave'"
  boveda write "database/config/$2" plugin_name=postgresql-database-plugin allowed_roles='*' username=vaultadmin password="$clave" \
    connection_url="postgresql://{{username}}:{{password}}@$2:5432/$3?sslmode=disable" >/dev/null && boveda write -f "database/rotate-root/$2" >/dev/null; }
boveda_rol() { # $1 rol en OpenBao, $2 host, $3 grupo de la BD, $4 vigencia, $5 atributos extra
  boveda write "database/roles/$1" db_name="$2" default_ttl="$4" max_ttl=24h \
    creation_statements="CREATE ROLE \"{{name}}\" LOGIN ${5:-} PASSWORD '{{password}}' VALID UNTIL '{{expiration}}'; GRANT $3 TO \"{{name}}\";" \
    revocation_statements="DROP ROLE IF EXISTS \"{{name}}\";" >/dev/null; }
