#!/usr/bin/env bash
# Prints a fresh set of passwords and keys for deploy/.env. Used by setup.sh and mac.sh.
set -euo pipefail
secret() { openssl rand -hex 24; }
cat <<EOF
POSTGRES_PASSWORD=$(secret)
VAT_OWNER_PASSWORD=$(secret)
VAT_APP_PASSWORD=$(secret)
KEYCLOAK_DB_PASSWORD=$(secret)
KEYCLOAK_ADMIN_PASSWORD=$(secret)
MINIO_PASSWORD=$(secret)
MASTER_KEY=$(openssl rand -base64 32)
EOF
