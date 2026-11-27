#!/usr/bin/env bash
# Starts the public demo again from scratch: deletes the database, the stored files, the demo stub's
# state and Keycloak's copy of the realm, then starts everything, which builds the demo year again and
# imports the realm with its original passwords. The HTTPS certificate is kept.
# deploy/setup.sh schedules this nightly. It can also be run by hand.
set -euo pipefail
cd "$(dirname "$0")"

DOCKER="docker"
docker info >/dev/null 2>&1 || DOCKER="sudo docker"

echo "$(date -u +%FT%TZ) Resetting the demo"
$DOCKER compose stop backend keycloak postgres minio
$DOCKER compose rm -f backend keycloak postgres minio
$DOCKER volume rm uaevat-demo_pgdata uaevat-demo_miniodata uaevat-demo_backenddata
$DOCKER compose up -d
echo "$(date -u +%FT%TZ) Started. The demo year takes a few minutes to build."
