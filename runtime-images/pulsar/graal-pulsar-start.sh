#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Starts Pulsar in standalone mode (run-orchestrator.md §4.4): broker, BookKeeper and
# metadata store in the same process, ports 6650 (binary) and 8080 (HTTP admin).
# Data under $PULSAR_DATA_DIR (StatefulSet persistent volume), logs under
# $PULSAR_LOG_DIR (/tmp): nothing else is written, read-only root possible.
# The arguments are passed to `pulsar standalone` (e.g. --advertised-address).
set -euo pipefail

data="${PULSAR_DATA_DIR:-/pulsar/data}"
mkdir -p "${PULSAR_LOG_DIR:-/tmp/pulsar/logs}" "$data/standalone"

exec /pulsar/bin/pulsar standalone \
  --bookkeeper-dir "$data/standalone/bookkeeper" \
  --metadata-dir "$data/standalone/metadata" \
  "$@"
