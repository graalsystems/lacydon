#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Démarre Pulsar en standalone (orchestrateur-runs.md §4.4) : broker, BookKeeper et
# magasin de métadonnées dans le même processus, ports 6650 (binaire) et 8080 (admin HTTP).
# Données sous $PULSAR_DATA_DIR (volume persistant du StatefulSet), journaux sous
# $PULSAR_LOG_DIR (/tmp) : rien d'autre n'est écrit, racine en lecture seule possible.
# Les arguments sont transmis à `pulsar standalone` (ex. --advertised-address).
set -euo pipefail

data="${PULSAR_DATA_DIR:-/pulsar/data}"
mkdir -p "${PULSAR_LOG_DIR:-/tmp/pulsar/logs}" "$data/standalone"

exec /pulsar/bin/pulsar standalone \
  --bookkeeper-dir "$data/standalone/bookkeeper" \
  --metadata-dir "$data/standalone/metadata" \
  "$@"
