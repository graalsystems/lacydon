#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke kafka: simulated PSA restricted (--cap-drop=ALL, no-new-privileges, WITHOUT --user),
# read-only root (--read-only + tmpfs on /tmp, /workspace and HOME, like the
# pod's emptyDirs), then: KRaft node started, topic created, one message produced then consumed.
# Usage: runtime-images/kafka/smoke.sh [image]   (default graal-rt-test/kafka:4.3.1)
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

fail() { echo "FAILED: $*" >&2; docker logs --tail 40 "$NAME" >&2 2>/dev/null || true; exit 1; }
cleanup() { docker rm -f "$NAME" >/dev/null 2>&1 || true; }
trap cleanup EXIT

echo "== default identity (without --user)"
uid=$(docker run --rm "${PSA[@]}" "$IMG" id -u)
[ "$uid" = 10001 ] || fail "id -u = $uid, expected 10001"
docker run --rm "${PSA[@]}" "$IMG" sh -c 'id; curl --version | head -1; test -x /usr/bin/tini && echo "tini: /usr/bin/tini"'

echo "== starting the node (read-only root)"
docker run -d --name "$NAME" "${PSA[@]}" "${RO[@]}" "$IMG" >/dev/null
pid1=$(docker exec "$NAME" cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1, expected tini"
echo "PID 1 = $pid1"

for _ in $(seq 1 60); do
  if docker exec "$NAME" "$BIN/kafka-topics.sh" --bootstrap-server "$BOOT" --list >/dev/null 2>&1; then
    ready=1; break
  fi
  sleep 2
done
[ "${ready:-0}" = 1 ] || fail "broker not ready after 120 s"

echo "== topic, production, consommation"
docker exec "$NAME" "$BIN/kafka-topics.sh" --bootstrap-server "$BOOT" \
  --create --topic smoke --partitions 1 --replication-factor 1
MSG="graal-smoke-$(date +%s)"
echo "$MSG" | docker exec -i "$NAME" "$BIN/kafka-console-producer.sh" \
  --bootstrap-server "$BOOT" --topic smoke
got=$(docker exec "$NAME" "$BIN/kafka-console-consumer.sh" --bootstrap-server "$BOOT" \
  --topic smoke --from-beginning --max-messages 1 --timeout-ms 30000 2>/dev/null)
[ "$got" = "$MSG" ] || fail "consumed message '$got', expected '$MSG'"
echo "consumed: $got"

echo "OK kafka: uid 10001, tini PID 1, RO root, 1-node KRaft, produced then consumed"
