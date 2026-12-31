#!/bin/sh
# CA raíz fuera de línea. Se ejecuta en un equipo sin red; lo único que entra es un CSR y lo único que sale, certificados.
# Requiere openssl y GO_RAIZ_CLAVE_ARCHIVO: archivo con la frase que cifra la clave de la raíz.
#
#   raiz.sh crear <carpeta>                          clave cifrada y certificado de la raíz (10 años)
#   raiz.sh intermedia <carpeta> <csr> <salida>      firma lo que dio `pki.sh csr`; la salida va a `pki.sh instalar` (3 años)
#   raiz.sh nodo <carpeta> <salida> <nombre-dns>...  clave y certificado TLS de un nodo de OpenBao (1 año)
set -eu
umask 077
orden=${1:?falta la orden}; c=${2:?falta la carpeta}; shift 2
frase=file:${GO_RAIZ_CLAVE_ARCHIVO:?falta GO_RAIZ_CLAVE_ARCHIVO}
ext=$(mktemp); trap 'rm -f "$ext"' EXIT
firmar() { openssl x509 -req -in "$1" -CA "$c/raiz.pem" -CAkey "$c/raiz.key" -passin "$frase" -set_serial "0x$(openssl rand -hex 16)" -sha384 -days "$2" -extfile "$ext"; }

case $orden in
crear)
  mkdir -p "$c"
  if [ -e "$c/raiz.key" ]; then echo "ya hay una raíz en $c" >&2; exit 2; fi
  openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-384 -aes-256-cbc -pass "$frase" -out "$c/raiz.key"
  openssl req -new -key "$c/raiz.key" -passin "$frase" -subj "/CN=GO raiz" -out "$c/raiz.csr"
  printf 'basicConstraints=critical,CA:TRUE,pathlen:1\nkeyUsage=critical,keyCertSign,cRLSign\nsubjectKeyIdentifier=hash\n' >"$ext"
  openssl x509 -req -in "$c/raiz.csr" -signkey "$c/raiz.key" -passin "$frase" -set_serial "0x$(openssl rand -hex 16)" -sha384 -days 3650 -extfile "$ext" -out "$c/raiz.pem"
  rm "$c/raiz.csr"
  ;;
intermedia)
  csr=${1:?falta el CSR}; salida=${2:?falta la salida}
  openssl req -in "$csr" -noout -verify -subject # el nombre queda a la vista de quien firma
  # Las extensiones las pone la raíz: lo que pida el CSR no cuenta. pathlen:0 = no puede crear más intermedias.
  printf 'basicConstraints=critical,CA:TRUE,pathlen:0\nkeyUsage=critical,keyCertSign,cRLSign\nsubjectKeyIdentifier=hash\nauthorityKeyIdentifier=keyid\n' >"$ext"
  { firmar "$csr" 1095; cat "$c/raiz.pem"; } >"$salida"
  ;;
nodo)
  salida=${1:?falta la salida}; shift; [ $# -gt 0 ] || { echo "falta el nombre DNS" >&2; exit 2; }
  nombres=$(printf ',DNS:%s' "$@")
  mkdir -p "$salida"
  openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$salida/nodo.key"
  openssl req -new -key "$salida/nodo.key" -subj "/CN=$1" -out "$salida/nodo.csr"
  printf 'basicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature\nextendedKeyUsage=serverAuth\nsubjectAltName=%s\nauthorityKeyIdentifier=keyid\n' "${nombres#,}" >"$ext"
  firmar "$salida/nodo.csr" 365 >"$salida/nodo.pem"
  rm "$salida/nodo.csr"; cp "$c/raiz.pem" "$salida/ca.pem"
  ;;
*) echo "orden desconocida: $orden" >&2; exit 2 ;;
esac
