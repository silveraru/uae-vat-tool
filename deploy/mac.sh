#!/usr/bin/env bash
# Runs the public demo on this Mac and puts it on the internet through Tailscale Funnel, at
# https://<this Mac's name>.<your tailnet>.ts.net. Free, but the site is only up while the Mac is on,
# awake and online. See "On your Mac" in deploy/README.md.
#
#   deploy/mac.sh          start, or rebuild after a code change, then keep the Mac awake until Ctrl+C
#   deploy/mac.sh stop     take the site off the internet and stop it (the data is kept)
#   deploy/mac.sh reset    start again from a fresh demo year
set -euo pipefail
cd "$(dirname "$0")"

PORT=18300

TS=$(command -v tailscale || true)
[ -n "$TS" ] || [ ! -x /Applications/Tailscale.app/Contents/MacOS/Tailscale ] || TS=/Applications/Tailscale.app/Contents/MacOS/Tailscale
if [ -z "$TS" ]; then
  echo "Tailscale isn't installed. Get the Mac app from https://tailscale.com/download/mac, sign in, then run this again." >&2
  exit 1
fi

if ! docker info >/dev/null 2>&1; then
  echo "Docker isn't running. Start Docker Desktop, then run this again." >&2
  exit 1
fi

case "${1:-start}" in
  stop)
    "$TS" funnel reset
    docker compose stop
    echo "Stopped. The site is off the internet. Run deploy/mac.sh to start it again."
    exit 0
    ;;
  reset)
    ./reset.sh
    ;;
  start)
    ;;
  *)
    echo "Usage: deploy/mac.sh [start|stop|reset]" >&2
    exit 1
    ;;
esac

# This Mac's name on the tailnet, which becomes the site's address.
status=$("$TS" status --json 2>/dev/null || true)
dns=$(printf '%s' "$status" | python3 -c 'import json,sys
try:
    d = json.load(sys.stdin)
except ValueError:
    sys.exit()
if d.get("BackendState") == "Running":
    print(d["Self"]["DNSName"].rstrip("."))' || true)
if [ -z "$dns" ]; then
  echo "Tailscale isn't signed in. Open the Tailscale app from the menu bar, sign in, then run this again." >&2
  exit 1
fi
site_url="https://$dns"

# Secrets are made once and kept. The address is updated if the Mac's tailnet name has changed.
if [ ! -f .env ]; then
  echo "Writing deploy/.env"
  umask 077
  {
    echo "SITE_URL=$site_url"
    echo "SITE_ADDRESS=:80"
    echo "HTTP_BIND=127.0.0.1:$PORT"
    echo "HTTPS_BIND=127.0.0.1:$((PORT + 1))"
    echo "TRUSTED_PROXIES=private_ranges"
    ./secrets.sh
  } > .env
elif ! grep -qx "SITE_ADDRESS=:80" .env; then
  echo "deploy/.env was written by setup.sh for a server, not for this Mac. Move it aside to start afresh." >&2
  exit 1
elif ! grep -qx "SITE_URL=$site_url" .env; then
  echo "The Mac's tailnet name has changed. Updating the address to $site_url"
  sed -i '' "s#^SITE_URL=.*#SITE_URL=$site_url#" .env
fi

echo "Building and starting. The first build takes several minutes."
docker compose up -d --build --remove-orphans

echo "Waiting for the backend"
until docker compose logs backend 2>/dev/null | grep -q "Started VatToolApplication"; do
  if docker compose logs backend 2>/dev/null | grep -q "APPLICATION FAILED TO START"; then
    echo "The backend failed to start. See: docker compose -f $(pwd)/docker-compose.yml logs backend" >&2
    exit 1
  fi
  sleep 3
done
if docker compose logs backend 2>/dev/null | grep -q "Building the demo year" \
    && ! docker compose logs backend 2>/dev/null | grep -q "Demo year ready"; then
  echo "Building the demo year. This takes a minute or two."
  until docker compose logs backend 2>/dev/null | grep -q "Demo year ready"; do sleep 3; done
fi

echo "Putting it on the internet. The first time, Tailscale may print a link to approve Funnel. Open it, approve, and this carries on."
"$TS" funnel --bg "$PORT"

echo
echo "Live at $site_url"
echo "Sign in as preparer, reviewer, partner, approver, auditor or admin (password demo-pass-1)."
echo
echo "Keeping the Mac awake. Leave this window open and the Mac plugged in, with the lid open."
echo "Press Ctrl+C to let it sleep again; the site stops answering while the Mac sleeps."
echo "To take the site off the internet: deploy/mac.sh stop"
exec caffeinate -dims
