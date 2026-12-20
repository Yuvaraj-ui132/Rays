#!/usr/bin/env bash
set -euo pipefail

: "${PAYMENTS_DB:?PAYMENTS_DB must be set}"
: "${PAYMENTS_DB_USER:?PAYMENTS_DB_USER must be set}"
: "${PAYMENTS_DB_PASSWORD:?PAYMENTS_DB_PASSWORD must be set}"

psql -v ON_ERROR_STOP=1 --username "${POSTGRES_USER}" --dbname "${POSTGRES_DB}" \
  -v payments_db="${PAYMENTS_DB}" \
  -v payments_user="${PAYMENTS_DB_USER}" \
  -v payments_password="${PAYMENTS_DB_PASSWORD}" <<'EOSQL'
SELECT format('CREATE ROLE %I WITH LOGIN PASSWORD %L NOSUPERUSER NOCREATEDB NOCREATEROLE', :'payments_user', :'payments_password')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'payments_user')
\gexec

SELECT format('CREATE DATABASE %I OWNER %I', :'payments_db', :'payments_user')
WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = :'payments_db')
\gexec
EOSQL
