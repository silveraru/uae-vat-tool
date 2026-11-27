# The web server for the public demo: Caddy serving the built front end, with HTTPS from Let's Encrypt,
# and forwarding /api to the backend and the sign-in pages to Keycloak. Built from the repository root.
FROM node:22-bookworm-slim AS build
WORKDIR /src
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY frontend/ ./
ARG SITE_URL
RUN test -n "$SITE_URL" && VITE_OIDC_AUTHORITY="$SITE_URL/realms/uaevat" npm run build

FROM caddy:2.10-alpine
COPY --from=build /src/dist /srv
COPY deploy/Caddyfile /etc/caddy/Caddyfile
