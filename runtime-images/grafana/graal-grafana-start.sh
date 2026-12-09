#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Crée les répertoires de données et de journaux (dans /tmp, éphémères) puis passe la
# main au script de démarrage amont (/run.sh : variables GF_*__FILE, `grafana server`).
set -euo pipefail
mkdir -p "$GF_PATHS_DATA" "$GF_PATHS_LOGS"
exec /run.sh "$@"
