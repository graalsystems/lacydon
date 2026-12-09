#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Démarre un nœud Kafka KRaft avec les scripts de l'image amont (/etc/kafka/docker/run),
# qui traduisent les variables KAFKA_* en server.properties.
#
# - Configuration finale écrite dans /tmp/kafka/config (cible du lien /opt/kafka/config) :
#   aucune écriture hors de /tmp, compatible readOnlyRootFilesystem.
# - StatefulSet (orchestrateur-runs.md §4.4) : si KAFKA_NODE_ID n'est pas posé et que
#   POD_NAME l'est (API descendante, §2.6), l'identifiant du nœud est l'ordinal du pod.
# - Sans aucune variable : nœud unique broker+contrôleur, PLAINTEXT sur localhost:9092,
#   contrôleur sur 9093, données dans /tmp/kraft-combined-logs (défauts amont).
set -euo pipefail

mkdir -p /tmp/kafka/config
cp -rn /opt/kafka/config.dist/. /tmp/kafka/config/

if [[ -z "${KAFKA_NODE_ID:-}" && -n "${POD_NAME:-}" ]]; then
  export KAFKA_NODE_ID="${POD_NAME##*-}"
fi

exec /etc/kafka/docker/run "$@"
