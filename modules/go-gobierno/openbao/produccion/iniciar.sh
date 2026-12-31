#!/bin/sh
# Deja listo un clúster recién iniciado y abierto, y anula el token raíz. Desde entonces se administra con el token del IdP.
# Usa el token raíz en BAO_TOKEN. Se puede repetir mientras ese token exista.
#
#   iniciar.sh configurar <entorno> <emisor-idp> <url-jwks | @clave-publica.pem>
#   iniciar.sh cerrar                                  anula el token raíz; para otro hacen falta 3 de las 5 claves.
#                                                      Se niega si no votan los tres nodos: aún no se toleraría una caída
#
# Roles del IdP: openbao-admin-pki (certificados y aplicaciones), openbao-admin-bd (motores y roles de BD),
# openbao-auditor (solo lectura de la configuración). Ninguno debe tenerlo quien aprueba accesos: go-gobierno lo rechaza.
set -eu
orden=${1:?falta la orden}; shift
if [ "$orden" = cerrar ]; then
  # Un nodo recién unido copia datos, pero no vota hasta unos segundos después. Sin tres votos, perder el líder detiene el clúster.
  votan=$(bao operator raft list-peers -format=json | tr -d ' \n' | grep -o '"voter":true' | wc -l)
  [ "$votan" -ge 3 ] || { echo "solo votan $votan nodos; repite cuando sean tres" >&2; exit 3; }
  bao token revoke -self >/dev/null; exit
fi
[ "$orden" = configurar ] || { echo "orden desconocida: $orden" >&2; exit 2; }
entorno=${1:?falta el entorno}; emisor=${2:?falta el emisor}; claves=${3:?faltan las claves del IdP}
echo "$entorno" | grep -Eqx '[a-z0-9][a-z0-9_-]{0,62}' || { echo "entorno no válido" >&2; exit 2; }

# Primero la auditoría: si no se puede escribir, OpenBao deja de atender. Los secretos se guardan como resumen, no en claro.
bao audit list -format=json 2>/dev/null | grep -q '"file/"' || bao audit enable file file_path=/openbao/logs/auditoria.log >/dev/null
bao secrets list -format=json | grep -q '"database/"' || bao secrets enable database >/dev/null
bao auth list -format=json | grep -q '"jwt/"' || bao auth enable jwt >/dev/null
for t in cert approle; do bao auth list -format=json | grep -q "\"$t/\"" || bao auth enable "$t" >/dev/null; done

bao policy write openbao-admin-pki - >/dev/null <<P
path "sys/mounts" { capabilities = ["read"] }
path "sys/mounts/pki_$entorno" { capabilities = ["create", "update"] }
path "sys/mounts/pki_$entorno/tune" { capabilities = ["read", "update"] }
path "sys/auth" { capabilities = ["read"] }
path "sys/policies/acl/$entorno.*" { capabilities = ["create", "read", "update", "delete"] }
path "pki_$entorno/*" { capabilities = ["create", "read", "update", "delete", "list"] }
path "pki_$entorno/root/*" { capabilities = ["deny"] }
path "auth/cert/certs/$entorno.*" { capabilities = ["create", "read", "update", "delete"] }
path "auth/approle/role/$entorno.*" { capabilities = ["create", "read", "update", "delete"] }
path "auth/token/accessors" { capabilities = ["list", "sudo"] }
path "auth/token/lookup-accessor" { capabilities = ["update"] }
path "auth/token/revoke-accessor" { capabilities = ["update"] }
P
bao policy write openbao-admin-bd - >/dev/null <<P
path "database/config/*" { capabilities = ["create", "read", "update", "delete", "list"] }
path "database/roles/*" { capabilities = ["create", "read", "update", "delete", "list"] }
path "database/rotate-root/*" { capabilities = ["update"] }
path "database/creds/*" { capabilities = ["deny"] }
P
bao policy write openbao-auditor - >/dev/null <<P
path "sys/policies/acl/*" { capabilities = ["read", "list"] }
path "sys/audit" { capabilities = ["read", "sudo"] }
path "sys/mounts" { capabilities = ["read"] }
path "sys/auth" { capabilities = ["read"] }
path "auth/cert/certs/*" { capabilities = ["read", "list"] }
path "database/roles/*" { capabilities = ["read", "list"] }
P

case $claves in
@*) bao write auth/jwt/config bound_issuer="$emisor" jwt_validation_pubkeys="$claves" >/dev/null ;;
*) bao write auth/jwt/config bound_issuer="$emisor" jwks_url="$claves" >/dev/null ;;
esac
for rol in openbao-admin-pki openbao-admin-bd openbao-auditor; do
  bao write "auth/jwt/role/$rol" - >/dev/null <<J
{"role_type": "jwt", "user_claim": "sub", "bound_audiences": ["openbao"], "bound_claims": {"/realm_access/roles": ["$rol"]},
 "token_policies": ["$rol"], "token_no_default_policy": true, "token_ttl": "30m", "token_max_ttl": "30m"}
J
done
