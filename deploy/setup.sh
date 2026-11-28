#!/usr/bin/env bash
# Sets up the public demo on a fresh Ubuntu server (Oracle Cloud, AWS EC2 via deploy/aws.sh, or any other).
# Run it from the repository, as a user that can sudo:   deploy/setup.sh https://your-name.duckdns.org
# Running it again later rebuilds and restarts with the latest code, keeping the data and secrets.
# With NO_BUILD=1 it builds nothing and starts the images already loaded on the server (deploy/aws.sh does this).
set -euo pipefail
cd "$(dirname "$0")"

site_url="${1:-}"
if [ ! -f .env ] && [ -z "$site_url" ]; then
  echo "Usage: deploy/setup.sh https://<your host name>" >&2
  exit 1
fi

# Docker, from Docker's own install script.
if ! command -v docker >/dev/null 2>&1; then
  echo "Installing Docker"
  curl -fsSL https://get.docker.com | sudo sh
  sudo usermod -aG docker "$USER"
fi
DOCKER="docker"
docker info >/dev/null 2>&1 || DOCKER="sudo docker"

# Oracle's Ubuntu images reject everything but SSH in the machine's own firewall, on top of the
# cloud's security list. Let the web ports through, once.
if command -v iptables >/dev/null 2>&1 && ! sudo iptables -C INPUT -p tcp --dport 443 -j ACCEPT 2>/dev/null; then
  echo "Opening ports 80 and 443 in the server's firewall"
  for port in 80 443; do
    sudo iptables -I INPUT 1 -p tcp --dport "$port" -j ACCEPT
  done
  sudo iptables -I INPUT 1 -p udp --dport 443 -j ACCEPT
  if command -v netfilter-persistent >/dev/null 2>&1; then
    sudo netfilter-persistent save
  fi
fi

# Secrets are made once and kept, so a rerun does not lock the app out of its own database.
if [ ! -f .env ]; then
  echo "Writing deploy/.env"
  umask 077
  { echo "SITE_URL=${site_url%/}"; ./secrets.sh; } > .env
elif [ -n "$site_url" ] && ! grep -qx "SITE_URL=${site_url%/}" .env; then
  echo "deploy/.env already names a different SITE_URL. Edit it by hand if you mean to change it." >&2
  exit 1
fi

# With less than 3 GB of memory (a 2 GB server), cap what the Java heaps, MinIO, Postgres and the backend's
# idle database connections may take, once. Delete these lines from deploy/.env after moving to a bigger machine.
mem_mb=$(awk '/^MemTotal:/ {print int($2 / 1024)}' /proc/meminfo)
if [ "$mem_mb" -lt 3072 ] && ! grep -q '^BACKEND_JAVA_OPTS=' .env; then
  echo "Only $mem_mb MB of memory: writing smaller memory settings to deploy/.env"
  cat >> .env <<'EOF'
BACKEND_JAVA_OPTS="-XX:+UseSerialGC -Xmx448m -XX:+ExitOnOutOfMemoryError -Dspring.datasource.hikari.maximum-pool-size=10 -Dspring.datasource.hikari.minimum-idle=2"
KEYCLOAK_HEAP="-Xms64m -Xmx320m"
MINIO_GOMEMLIMIT=128MiB
PG_SHARED_BUFFERS=64MB
EOF
fi

if [ "${NO_BUILD:-}" = "1" ]; then
  echo "Starting the images already on this server"
  $DOCKER compose up -d --no-build --remove-orphans
else
  echo "Building and starting. The first build takes several minutes."
  $DOCKER compose up -d --build --remove-orphans
fi

# Every night at 03:00 Dubai time (23:00 UTC) the demo starts again from a fresh demo year.
script="$(pwd)/reset.sh"
if ! crontab -l 2>/dev/null | grep -qF "$script"; then
  echo "Scheduling the nightly reset"
  # crontab -l fails when there is no crontab yet, which set -e would otherwise turn into a silent exit.
  (crontab -l 2>/dev/null || true; echo "0 23 * * * $script >> $(pwd)/reset.log 2>&1") | crontab -
fi

site=$(grep '^SITE_URL=' .env | cut -d= -f2-)
echo
echo "Started. The backend builds the demo year on first start, which takes a few minutes."
echo "Follow it with:  $DOCKER compose -f $(pwd)/docker-compose.yml logs -f backend"
echo "Then open $site and sign in as preparer, reviewer, partner, approver, auditor or admin (password demo-pass-1)."
