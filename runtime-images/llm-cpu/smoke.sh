#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke llm-cpu — PSA restricted simulé (--cap-drop=ALL, no-new-privileges, SANS --user), racine en
# lecture seule (--read-only + tmpfs /tmp, comme l'emptyDir du pod), SANS RÉSEAU sortant
# (--network none : les modèles sont dans l'image), puis :
#   1. uid 10001, PID 1 = tini, curl ;
#   2. le serveur répond sur l'API compatible OpenAI : /v1/models liste le modèle cuit ;
#   3. un vrai vecteur (nomic-embed-text, dimension 768).
# Usage : runtime-images/llm-cpu/smoke.sh [image]   (défaut graal-rt-test/llm-cpu:0.32.5)
set -euo pipefail

IMG="${1:-graal-rt-test/llm-cpu:0.32.5}"
NAME="graal-rt-smoke-llm-cpu-$$"
fail() { echo "ÉCHEC: $*" >&2; docker logs --tail 60 "$NAME" >&2 2>/dev/null || true; exit 1; }
cleanup() { docker rm -f "$NAME" >/dev/null 2>&1 || true; }
trap cleanup EXIT

docker run -d --name "$NAME" --cap-drop=ALL --security-opt=no-new-privileges --network none \
  --read-only --tmpfs /tmp:rw,exec,mode=1777 "$IMG" >/dev/null
x() { docker exec "$NAME" "$@"; }

[ "$(x id -u)" = "10001" ] || fail "uid attendu 10001, obtenu $(x id -u)"
[ "$(x cat /proc/1/comm)" = "tini" ] || fail "PID 1 n'est pas tini"
x curl --version >/dev/null || fail "curl absent"
for i in $(seq 1 60); do x curl -fsS http://127.0.0.1:11434/api/version >/dev/null 2>&1 && break; sleep 1; done
models=$(x curl -fsS http://127.0.0.1:11434/v1/models) || fail "/v1/models"
echo "$models" | grep -q 'nomic-embed-text' || fail "nomic-embed-text absent : $models"
vector=$(x curl -fsS http://127.0.0.1:11434/v1/embeddings -H 'Content-Type: application/json' \
  -d '{"model":"nomic-embed-text","input":"consommation électrique régionale"}') || fail "vecteur"
dim=$(echo "$vector" | python3 -c 'import json,sys; print(len(json.load(sys.stdin)["data"][0]["embedding"]))')
[ "$dim" = "768" ] || fail "dimension attendue 768, obtenue $dim"
echo "SMOKE llm-cpu OK"
