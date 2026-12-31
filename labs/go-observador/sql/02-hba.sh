#!/bin/bash
# El observador y OpenBao entran solo con clave; el resto del laboratorio sigue sin ella.
{ echo "host all vaultadmin,+rol_observador,+rol_carga all scram-sha-256"; cat "$PGDATA/pg_hba.conf"; echo "host replication all all trust"; } > /tmp/hba
cat /tmp/hba > "$PGDATA/pg_hba.conf"
