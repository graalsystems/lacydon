#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke kafka — PSA restricted simulé (--cap-drop=ALL, no-new-privileges, SANS --user),
# racine en lecture seule (--read-only + tmpfs sur /tmp, /workspace et HOME, comme les
# emptyDir du pod), puis : nœud KRaft démarré, topic créé, un message produit puis consommé.
# Usage : runtime-images/kafka/smoke.sh [image]   (défaut graal-rt-test/kafka:4.3.1)
set -euo pipefail

IMG="${1:-graal-rt-test/kafka:4.3.1}"
NAME="graal-rt-smoke-kafka-$$"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,mode=1777
    --tmpfs /workspace:rw,exec,mode=1777
    --tmpfs /home/graal:rw,exec,mode=1777)
BIN=/opt/kafka/bin
BOOT=localhost:9092

fail() { echo "ÉCHEC: $*" >&2; docker logs --tail 40 "$NAME" >&2 2>/dev/null || true; exit 1; }
cleanup() { docker rm -f "$NAME" >/dev/null 2>&1 || true; }
trap cleanup EXIT

echo "== identité par défaut (sans --user)"
uid=$(docker run --rm "${PSA[@]}" "$IMG" id -u)
[ "$uid" = 10001 ] || fail "id -u = $uid, attendu 10001"
docker run --rm "${PSA[@]}" "$IMG" sh -c 'id; curl --version | head -1; test -x /usr/bin/tini && echo "tini: /usr/bin/tini"'

echo "== démarrage du nœud (racine en lecture seule)"
docker run -d --name "$NAME" "${PSA[@]}" "${RO[@]}" "$IMG" >/dev/null
pid1=$(docker exec "$NAME" cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1, attendu tini"
echo "PID 1 = $pid1"

for _ in $(seq 1 60); do
  if docker exec "$NAME" "$BIN/kafka-topics.sh" --bootstrap-server "$BOOT" --list >/dev/null 2>&1; then
    ready=1; break
  fi
  sleep 2
done
[ "${ready:-0}" = 1 ] || fail "broker non prêt après 120 s"

echo "== topic, production, consommation"
docker exec "$NAME" "$BIN/kafka-topics.sh" --bootstrap-server "$BOOT" \
  --create --topic smoke --partitions 1 --replication-factor 1
MSG="graal-smoke-$(date +%s)"
echo "$MSG" | docker exec -i "$NAME" "$BIN/kafka-console-producer.sh" \
  --bootstrap-server "$BOOT" --topic smoke
got=$(docker exec "$NAME" "$BIN/kafka-console-consumer.sh" --bootstrap-server "$BOOT" \
  --topic smoke --from-beginning --max-messages 1 --timeout-ms 30000 2>/dev/null)
[ "$got" = "$MSG" ] || fail "message consommé '$got', attendu '$MSG'"
echo "consommé : $got"

echo "OK kafka : uid 10001, tini PID 1, racine RO, KRaft 1 nœud, produit puis consommé"
