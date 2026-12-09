#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Démarre l'espace Superset (orchestrateur-runs.md §4.2) : métadonnées SQLite éphémères
# sous $SUPERSET_HOME, puis gunicorn (script amont run-server.sh) sur
# $SUPERSET_BIND_ADDRESS:$SUPERSET_PORT (127.0.0.1:8088 par défaut).
# Le document de conception cite `superset run`, qui est le serveur de développement de
# Flask ; gunicorn est le serveur de production de l'image amont.
set -euo pipefail

if [[ -z "${SUPERSET_SECRET_KEY:-}" ]]; then
  # Clé de session propre au pod, jamais imprimée ; voir superset_config.py.
  SUPERSET_SECRET_KEY=$(python -c 'import secrets; print(secrets.token_urlsafe(48))')
  export SUPERSET_SECRET_KEY
fi

mkdir -p "${SUPERSET_HOME:-/tmp/superset}"
superset db upgrade
superset init
exec /app/docker/entrypoints/run-server.sh "$@"
