#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Creates the data and log directories (in /tmp, ephemeral) then hands over
# to the upstream startup script (/run.sh: GF_*__FILE variables, `grafana server`).
set -euo pipefail
mkdir -p "$GF_PATHS_DATA" "$GF_PATHS_LOGS"
exec /run.sh "$@"
