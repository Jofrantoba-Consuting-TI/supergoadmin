#!/bin/sh
# Identidad de aplicaciones con OpenBao PKI. Usa la orden `bao` ya autenticada (BAO_ADDR, BAO_TOKEN, BAO_CACERT).
#
#   pki.sh csr <entorno>                                       pide la intermedia: se firma con la raíz, fuera de línea (raiz.sh)
#   pki.sh instalar <entorno> <cadena.pem>                     instala la intermedia firmada, seguida de la raíz
#   pki.sh laboratorio <entorno>                               las dos anteriores con una raíz dentro de OpenBao: solo pruebas
#   pki.sh gobierno <entorno> <nombre-dns> [rol-bd]...         certificado de go-gobierno y las credenciales de BD que entrega
#   pki.sh componente <entorno> <app> <componente> [rol-bd]... certificado propio. Sin rol-bd (recomendado), las credenciales las pide a go-gobierno
#   pki.sh primer-secreto <entorno> <app> <componente>         role_id y secret_id de un solo uso, para el primer certificado
#   pki.sh baja <entorno> <app> <componente>                   no obtiene nada más; sus sesiones y usuarios de BD se borran
#
# Se puede repetir: vuelve a escribir la configuración, pero no reemplaza una CA que ya existe.
set -eu
DOMINIO=${DOMINIO:-supergoadmin.io}
VIGENCIA_CERT=${VIGENCIA_CERT:-1h}
# El doble, como mínimo, de lo que dura una credencial de BD: al vencer el token, OpenBao borra los usuarios que creó.
VIGENCIA_TOKEN=${VIGENCIA_TOKEN:-2h}
VIGENCIA_SECRETO=${VIGENCIA_SECRETO:-10m}

nombre() { # solo lo que admite el registro de go-gobierno: así ningún nombre cambia una ruta ni una política
  for n in "$@"; do echo "$n" | grep -Eqx '[a-z0-9][a-z0-9_-]{0,62}' || { echo "nombre no válido: $n" >&2; exit 2; }; done
}
activar() { # <ruta> <tipo> <secrets|auth> [opciones]
  bao "$3" list -format=json | grep -q "\"$1/\"" || bao "$3" enable -path="$1" "$2" >/dev/null
}

tiene_ca() { bao read -field=certificate "$1/cert/ca" 2>/dev/null | grep -q BEGIN; }
preparar() {
  activar "$pki" pki secrets
  bao secrets tune -max-lease-ttl=26280h "$pki" >/dev/null
  activar cert cert auth
  activar approle approle auth
}
pedir_csr() { bao write -field=csr "$pki/intermediate/generate/internal" common_name="GO $entorno" key_type=ec key_bits=384; }
permiso_bd() { for rol in "$@"; do nombre "$rol"; printf 'path "database/creds/%s" { capabilities = ["read"] }\n' "$rol"; done; }
entrada() { # <rol> <spiffe-id>: entra con el certificado de su entorno y recibe solo su política
  bao write "auth/cert/certs/$1" certificate="$(bao read -field=certificate "$pki/cert/ca")" allowed_uri_sans="$2" \
    token_policies="$1" token_no_default_policy=true token_ttl="$VIGENCIA_TOKEN" token_max_ttl="$VIGENCIA_TOKEN" >/dev/null
}

orden=${1:?falta la orden}; entorno=${2:?falta el entorno}; shift 2; nombre "$entorno"
pki=pki_$entorno

case $orden in
csr)
  preparar
  if tiene_ca "$pki"; then echo "$pki ya tiene una CA" >&2; exit 2; fi
  pedir_csr
  ;;
instalar)
  bao write "$pki/intermediate/set-signed" certificate=@"${1:?falta la cadena}" >/dev/null
  ;;
laboratorio)
  activar pki_raiz pki secrets
  bao secrets tune -max-lease-ttl=87600h pki_raiz >/dev/null
  tiene_ca pki_raiz ||
    bao write pki_raiz/root/generate/internal common_name="GO raiz" key_type=ec key_bits=384 ttl=87600h >/dev/null
  preparar
  if ! tiene_ca "$pki"; then
    csr=$(pedir_csr)
    cert=$(bao write -field=certificate pki_raiz/root/sign-intermediate csr="$csr" common_name="GO $entorno" max_path_length=0 ttl=26280h)
    bao write "$pki/intermediate/set-signed" certificate="$cert
$(bao read -field=certificate pki_raiz/cert/ca)" >/dev/null
  fi
  ;;
gobierno)
  dns=${1:?falta el nombre DNS}; shift
  id=spiffe://$entorno.$DOMINIO/go/gobierno
  bao write "$pki/roles/go-gobierno" allowed_domains="$dns" allow_bare_domains=true allow_subdomains=false allow_localhost=false \
    allow_ip_sans=false allowed_uri_sans="$id" server_flag=true client_flag=true \
    key_type=ec key_bits=256 ttl="$VIGENCIA_CERT" max_ttl="$VIGENCIA_CERT" >/dev/null
  { printf 'path "%s/issue/go-gobierno" { capabilities = ["update"] }\n' "$pki"
    printf 'path "sys/leases/revoke" { capabilities = ["update"] }\n'
    printf 'path "auth/token/renew-self" { capabilities = ["update"] }\n'
    permiso_bd "$@"
  } | bao policy write "$entorno.go.gobierno" - >/dev/null
  entrada "$entorno.go.gobierno" "$id"
  ;;
componente)
  app=${1:?falta la aplicación}; comp=${2:?falta el componente}; shift 2; nombre "$app" "$comp"
  [ "$app" != go ] || { echo "la aplicación 'go' está reservada para go-gobierno" >&2; exit 2; }
  quien=$entorno.$app.$comp; [ ${#quien} -le 64 ] || { echo "nombre demasiado largo (64 como máximo): $quien" >&2; exit 2; }
  id=spiffe://$entorno.$DOMINIO/$app/$comp
  # El nombre común es obligatorio: con él registra OpenBao quién entró.
  bao write "$pki/roles/$quien" allowed_uri_sans="$id" allow_localhost=false allow_ip_sans=false \
    allowed_domains="$quien" allow_bare_domains=true cn_validations=disabled server_flag=false client_flag=true key_type=ec key_bits=256 ttl="$VIGENCIA_CERT" max_ttl="$VIGENCIA_CERT" >/dev/null
  { # su propio certificado y, si se indican, sus propias credenciales; nada más
    printf 'path "%s/issue/%s" { capabilities = ["update"] }\n' "$pki" "$quien"
    printf 'path "auth/token/renew-self" { capabilities = ["update"] }\n'
    [ $# = 0 ] || printf 'path "sys/leases/revoke" { capabilities = ["update"] }\n'
    permiso_bd "$@"
  } | bao policy write "$quien" - >/dev/null
  printf 'path "%s/issue/%s" { capabilities = ["update"] }\n' "$pki" "$quien" | bao policy write "$quien.alta" - >/dev/null
  entrada "$quien" "$id"
  # Primer certificado: un secreto de un solo uso que solo sirve para pedirlo.
  bao write "auth/approle/role/$quien" token_policies="$quien.alta" token_no_default_policy=true token_ttl=5m token_max_ttl=5m \
    token_num_uses=1 secret_id_num_uses=1 secret_id_ttl="$VIGENCIA_SECRETO" >/dev/null
  ;;
primer-secreto)
  nombre "$1" "$2"; quien=$entorno.$1.$2
  echo "role_id=$(bao read -field=role_id "auth/approle/role/$quien/role-id")"
  echo "secret_id=$(bao write -f -field=secret_id "auth/approle/role/$quien/secret-id")"
  ;;
baja)
  nombre "$1" "$2"; quien=$entorno.$1.$2
  bao delete "auth/cert/certs/$quien" >/dev/null
  bao delete "auth/approle/role/$quien" >/dev/null
  bao delete "$pki/roles/$quien" >/dev/null
  # Los tokens ya entregados pierden sus permisos en el acto; se anulan, con sus usuarios de BD.
  bao policy delete "$quien" >/dev/null; bao policy delete "$quien.alta" >/dev/null
  for a in $(bao list -format=json auth/token/accessors | tr -d '[]", '); do
    if bao token lookup -format=json -accessor "$a" 2>/dev/null | grep -q "\"$quien\""; then bao token revoke -accessor "$a" >/dev/null; fi
  done
  ;;
*) echo "orden desconocida: $orden" >&2; exit 2 ;;
esac
