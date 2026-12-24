#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Starts the Superset workspace (run-orchestrator.md §4.2): ephemeral SQLite metadata
# under $SUPERSET_HOME, then gunicorn (upstream run-server.sh script) on
# $SUPERSET_BIND_ADDRESS:$SUPERSET_PORT (127.0.0.1:8088 by default).
# The design document mentions `superset run`, which is the Flask development
# server; gunicorn is the production server of the upstream image.
set -euo pipefail

if [[ -z "${SUPERSET_SECRET_KEY:-}" ]]; then
  # Session key specific to the pod, never printed; see superset_config.py.
  SUPERSET_SECRET_KEY=$(python -c 'import secrets; print(secrets.token_urlsafe(48))')
  export SUPERSET_SECRET_KEY
fi

mkdir -p "${SUPERSET_HOME:-/tmp/superset}"
superset db upgrade
superset init
exec /app/docker/entrypoints/run-server.sh "$@"
