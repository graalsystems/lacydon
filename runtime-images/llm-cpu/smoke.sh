#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# llm-cpu smoke — simulated PSA restricted (--cap-drop=ALL, no-new-privileges, WITHOUT --user), read-only
# root (--read-only + tmpfs /tmp, like the pod’s emptyDir), NO outbound NETWORK
# (--network none: the models are in the image), then:
#   1. uid 10001, PID 1 = tini, curl;
#   2. the server answers on the OpenAI-compatible API: /v1/models lists the baked model;
#   3. a real vector (nomic-embed-text, dimension 768).
# Usage: runtime-images/llm-cpu/smoke.sh [image]   (default graal-rt-test/llm-cpu:0.32.5)
set -euo pipefail

IMG="${1:-graal-rt-test/llm-cpu:0.32.5}"
NAME="graal-rt-smoke-llm-cpu-$$"
fail() { echo "FAILED: $*" >&2; docker logs --tail 60 "$NAME" >&2 2>/dev/null || true; exit 1; }
cleanup() { docker rm -f "$NAME" >/dev/null 2>&1 || true; }
trap cleanup EXIT

docker run -d --name "$NAME" --cap-drop=ALL --security-opt=no-new-privileges --network none \
  --read-only --tmpfs /tmp:rw,exec,mode=1777 "$IMG" >/dev/null
x() { docker exec "$NAME" "$@"; }

[ "$(x id -u)" = "10001" ] || fail "uid expected 10001, got $(x id -u)"
[ "$(x cat /proc/1/comm)" = "tini" ] || fail "PID 1 is not tini"
x curl --version >/dev/null || fail "curl missing"
for i in $(seq 1 60); do x curl -fsS http://127.0.0.1:11434/api/version >/dev/null 2>&1 && break; sleep 1; done
models=$(x curl -fsS http://127.0.0.1:11434/v1/models) || fail "/v1/models"
echo "$models" | grep -q 'nomic-embed-text' || fail "nomic-embed-text missing: $models"
vector=$(x curl -fsS http://127.0.0.1:11434/v1/embeddings -H 'Content-Type: application/json' \
  -d '{"model":"nomic-embed-text","input":"consommation électrique régionale"}') || fail "vector"
dim=$(echo "$vector" | python3 -c 'import json,sys; print(len(json.load(sys.stdin)["data"][0]["embedding"]))')
[ "$dim" = "768" ] || fail "dimension expected 768, got $dim"
echo "SMOKE llm-cpu OK"
