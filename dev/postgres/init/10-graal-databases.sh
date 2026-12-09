#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Premier démarrage du volume postgres-data seulement (docker-entrypoint-initdb.d).
# Crée l'utilisateur applicatif graal + sa base, et la base de Keycloak.
# Les schémas reprennent ceux du legacy (un schéma par ancien service) ; Liquibase peut aussi
# les créer lui-même (IF NOT EXISTS des deux côtés). Pour tout rejouer : `docker compose -f dev/compose.yaml down -v`.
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
