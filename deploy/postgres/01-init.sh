#!/bin/sh
# Runs once, on an empty data volume. The same roles as infra/postgres/01-roles.sql, with the passwords
# from deploy/.env, and a database for Keycloak.
set -eu
psql -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB" <<SQL
CREATE ROLE vat_owner LOGIN PASSWORD '$VAT_OWNER_PASSWORD' NOSUPERUSER NOCREATEROLE NOCREATEDB NOBYPASSRLS;
CREATE ROLE vat_app   LOGIN PASSWORD '$VAT_APP_PASSWORD'   NOSUPERUSER NOCREATEROLE NOCREATEDB NOBYPASSRLS;
ALTER SCHEMA public OWNER TO vat_owner;
GRANT USAGE ON SCHEMA public TO vat_app;
REVOKE CREATE ON SCHEMA public FROM vat_app;
CREATE ROLE keycloak LOGIN PASSWORD '$KEYCLOAK_DB_PASSWORD';
CREATE DATABASE keycloak OWNER keycloak;
SQL
