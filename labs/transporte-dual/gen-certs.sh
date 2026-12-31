#!/usr/bin/env bash
# Genera material TLS de LABORATORIO (autofirmado, CN=localhost, SAN localhost/127.0.0.1)
# para los servidores del compose. NO apto para produccion. Nada de esto se versiona: ./tls
# esta en .gitignore. Requiere openssl (servidores) y, opcional, keytool (truststore PKCS12
# para clientes Java que verifiquen con VERIFY_IDENTITY / encrypt=strict).
set -euo pipefail
cd "$(dirname "$0")"

# En Git Bash/MSYS (Windows) evita que "/CN=..." se interprete como ruta. Inocuo en Linux.
export MSYS_NO_PATHCONV=1

OUT="tls"
mkdir -p "$OUT"
PASS="${TLS_STORE_PASS:-lab-tls-no-produccion}"

echo "· server.crt / server.key (autofirmado, SAN localhost,127.0.0.1, EKU serverAuth)"
openssl req -x509 -newkey rsa:2048 -nodes \
  -keyout "$OUT/server.key" -out "$OUT/server.crt" \
  -days 825 -subj "/CN=localhost/O=GO-LAB" \
  -addext "subjectAltName=DNS:localhost,IP:127.0.0.1" \
  -addext "extendedKeyUsage=serverAuth" >/dev/null 2>&1

if command -v keytool >/dev/null 2>&1; then
  echo "· truststore.p12 (CA de confianza para clientes Java MySQL/SQL Server)"
  rm -f "$OUT/truststore.p12"
  keytool -importcert -noprompt -alias go-tls \
    -file "$OUT/server.crt" \
    -keystore "$OUT/truststore.p12" -storetype PKCS12 \
    -storepass "$PASS" >/dev/null 2>&1
else
  echo "· keytool no disponible: se omite truststore.p12 (PostgreSQL usa server.crt como sslrootcert)"
fi

echo "Listo. Material en ./$OUT (gitignored). Passphrase truststore: $PASS"
