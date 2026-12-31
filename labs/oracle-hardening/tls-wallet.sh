#!/usr/bin/env bash
# TLS/TCPS para Oracle con wallet (GO-19 en Oracle). ADR-014.
# Recorre, dentro del contenedor Oracle, la configuración de servidor validada parcialmente en
# Oracle 19c (2026-12-14): orapki crea el wallet y el listener LEVANTA el endpoint TCPS:2484.
# El handshake completo (registro de servicios vía PMON sobre el nuevo listener) es un paso de DBA
# en el despliegue; aquí queda como config-as-code. NO apto para producción (cert autofirmado).
#
# Uso:  docker exec -i <oracle> bash < tls-wallet.sh    (requiere ORACLE_HOME y orapki en PATH)
set -euo pipefail

W="${WALLET_DIR:-/opt/oracle/wallet}"
WPWD="${WALLET_PWD:-Wallet_123}"
TNS="$ORACLE_HOME/network/admin"

# 1) Wallet auto-login con un cert de servidor autofirmado (CN=localhost). orapki (validado).
orapki wallet create -wallet "$W" -pwd "$WPWD" -auto_login
orapki wallet add    -wallet "$W" -pwd "$WPWD" -dn "CN=localhost" -keysize 2048 -self_signed -validity 365
orapki wallet export -wallet "$W" -pwd "$WPWD" -dn "CN=localhost" -cert /tmp/server.crt  # para el truststore del cliente

# 2) sqlnet.ora y listener.ora con el endpoint TCPS (validado: el listener expone tcps:2484).
cat > "$TNS/sqlnet.ora" <<EOF
WALLET_LOCATION=(SOURCE=(METHOD=FILE)(METHOD_DATA=(DIRECTORY=$W)))
SSL_CLIENT_AUTHENTICATION=FALSE
EOF
cat > "$TNS/listener.ora" <<EOF
WALLET_LOCATION=(SOURCE=(METHOD=FILE)(METHOD_DATA=(DIRECTORY=$W)))
SSL_CLIENT_AUTHENTICATION=FALSE
LISTENER=(DESCRIPTION_LIST=(DESCRIPTION=(ADDRESS=(PROTOCOL=TCP)(HOST=0.0.0.0)(PORT=1521))(ADDRESS=(PROTOCOL=TCPS)(HOST=0.0.0.0)(PORT=2484))))
EOF

# 3) Reiniciar el listener para tomar el endpoint TCPS (reload NO basta para cambios de ADDRESS).
lsnrctl stop; lsnrctl start
echo "Endpoints:"; lsnrctl status | grep -iE "PROTOCOL=tcps|PORT=2484" || true

# 4) (DBA) Asegurar el registro de servicios sobre el listener para servir ORCLCDB por TCPS.
#    Luego GO conecta por el borde con BordeBd ... ModoTransporte.TLS -> jdbc:oracle:thin:@tcps://...
#    con el cert de /tmp/server.crt en el truststore del cliente (javax.net.ssl.trustStore).
echo "Cert de servidor exportado en /tmp/server.crt (para el truststore del cliente GO)."
