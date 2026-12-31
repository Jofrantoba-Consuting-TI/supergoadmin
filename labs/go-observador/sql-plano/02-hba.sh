#!/bin/bash
{ echo "host all vaultadmin,+rol_control,+rol_datos all scram-sha-256"; cat "$PGDATA/pg_hba.conf"; } > /tmp/hba
cat /tmp/hba > "$PGDATA/pg_hba.conf"
