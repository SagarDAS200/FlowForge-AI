#!/bin/sh
# Sourced by the official PostgreSQL image on first initialization only.
# Flyway alone owns the application schema. The application is not a superuser.
(
    set -eu
    psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres \
        --set=app_password="$FLOWFORGE_DB_PASSWORD" <<'SQL'
CREATE ROLE flowforge LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION PASSWORD :'app_password';
CREATE DATABASE flowforge_demo OWNER flowforge;
SQL
)
