#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Starts a Kafka KRaft node with the scripts of the upstream image (/etc/kafka/docker/run),
# which translate the KAFKA_* variables into server.properties.
#
# - Final configuration written to /tmp/kafka/config (target of the /opt/kafka/config link):
#   no write outside /tmp, compatible with readOnlyRootFilesystem.
# - StatefulSet (run-orchestrator.md §4.4): if KAFKA_NODE_ID is not set and
#   POD_NAME is (downward API, §2.6), the node identifier is the pod ordinal.
# - Without any variable: single broker+controller node, PLAINTEXT on localhost:9092,
#   controller on 9093, data in /tmp/kraft-combined-logs (upstream defaults).
set -euo pipefail

mkdir -p /tmp/kafka/config
cp -rn /opt/kafka/config.dist/. /tmp/kafka/config/

if [[ -z "${KAFKA_NODE_ID:-}" && -n "${POD_NAME:-}" ]]; then
  export KAFKA_NODE_ID="${POD_NAME##*-}"
fi

exec /etc/kafka/docker/run "$@"
