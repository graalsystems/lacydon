#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# First startup of the postgres-data volume only (docker-entrypoint-initdb.d).
# Creates the graal application user + its database, and the Keycloak database.
# The schemas follow those of the legacy (one schema per former service); Liquibase can also
# create them itself (IF NOT EXISTS on both sides). To replay everything: `docker compose -f dev/compose.yaml down -v`.
set -eu

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres \
  -v graal_user="$GRAAL_DB_USER" -v graal_pw="$GRAAL_DB_PASSWORD" \
  -v kc_user="$KEYCLOAK_DB_USER" -v kc_pw="$KEYCLOAK_DB_PASSWORD" <<'EOSQL'
CREATE ROLE :"graal_user" LOGIN PASSWORD :'graal_pw';
CREATE DATABASE graal OWNER :"graal_user";
CREATE ROLE :"kc_user" LOGIN PASSWORD :'kc_pw';
CREATE DATABASE keycloak OWNER :"kc_user";
EOSQL

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname graal \
  -v graal_user="$GRAAL_DB_USER" <<'EOSQL'
CREATE SCHEMA IF NOT EXISTS s_system AUTHORIZATION :"graal_user";
CREATE SCHEMA IF NOT EXISTS s_tenant AUTHORIZATION :"graal_user";
CREATE SCHEMA IF NOT EXISTS s_iam AUTHORIZATION :"graal_user";
CREATE SCHEMA IF NOT EXISTS s_support AUTHORIZATION :"graal_user";
CREATE SCHEMA IF NOT EXISTS s_billing AUTHORIZATION :"graal_user";
CREATE SCHEMA IF NOT EXISTS s_notification AUTHORIZATION :"graal_user";
CREATE SCHEMA IF NOT EXISTS s_code AUTHORIZATION :"graal_user";
CREATE SCHEMA IF NOT EXISTS s_meta AUTHORIZATION :"graal_user";
CREATE SCHEMA IF NOT EXISTS s_firewall AUTHORIZATION :"graal_user";
CREATE SCHEMA IF NOT EXISTS s_lowcode AUTHORIZATION :"graal_user";
EOSQL
