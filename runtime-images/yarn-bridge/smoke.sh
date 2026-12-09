#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — yarn-bridge, sous contrainte PSA restricted simulée (cap-drop ALL, no-new-privileges, sans --user).
#
#   runtime-images/yarn-bridge/smoke.sh [image]      (défaut : graal-rt-test/yarn-bridge:1.0.0)
#
# Vérifie : identité 10001, tini en PID 1, curl, Hadoop 3.4.3 ; une clé trop courte empêche le démarrage (code 2) ;
# avec une clé, il écoute sur 8032 (RM) et 10020 (historique) en rootfs figé ; un client Hadoop stock SANS
# jeton est refusé par un message nommé (AccessControlException), jamais servi en SIMPLE.
set -euo pipefail
IMAGE="${1:-graal-rt-test/yarn-bridge:1.0.0}"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only --tmpfs /tmp:rw,exec,nosuid,mode=1777 --tmpfs /home/graal:rw,exec,nosuid,mode=1777)
NET="smoke-yarn-$$"
fail=0
pass() { printf 'PASS  %s\n' "$1"; }
ko()   { printf 'FAIL  %s\n' "$1"; fail=1; }
expect() { if [ "$2" = "$3" ]; then pass "$1 = $3"; else ko "$1 : attendu [$2], obtenu [$3]"; fi; }
cleanup() { docker rm -f "smoke-yb-$$" >/dev/null 2>&1 || true; docker network rm "$NET" >/dev/null 2>&1 || true; }
trap cleanup EXIT

expect "uid" "10001" "$(docker run --rm "${PSA[@]}" "$IMAGE" id -u)"
expect "PID 1" "tini" "$(docker run --rm "${PSA[@]}" "$IMAGE" sh -c 'cat /proc/1/comm')"
docker run --rm "${PSA[@]}" "$IMAGE" sh -c 'set -e; curl --version | head -1' >/dev/null && pass "curl" || ko "curl"
expect "hadoop" "Hadoop 3.4.3" "$(docker run --rm "${PSA[@]}" "$IMAGE" sh -c 'hadoop version 2>/dev/null | head -1')"
expect "python (PySpark sur YARN)" "3.11" "$(docker run --rm "${PSA[@]}" "$IMAGE" python3 -c 'import sys; print("%d.%d" % sys.version_info[:2])')"
rc=0; docker run --rm "${PSA[@]}" "${RO[@]}" -e GRAAL_YARN_TOKEN_KEY=courte -e GRAAL_API_INTERNAL_URL=http://x "$IMAGE" >/dev/null 2>&1 || rc=$?
expect "clé trop courte : le pont refuse de démarrer" "2" "$rc"

docker network create "$NET" >/dev/null
KEY="$(head -c 48 /dev/urandom | base64 | tr -d '/+=' | head -c 48)"
docker run -d --name "smoke-yb-$$" --network "$NET" --network-alias yb "${PSA[@]}" "${RO[@]}" \
  -e GRAAL_YARN_TOKEN_KEY="$KEY" -e GRAAL_API_INTERNAL_URL=http://graal-api.invalid:8080 "$IMAGE" >/dev/null
for _ in $(seq 1 60); do docker logs "smoke-yb-$$" 2>&1 | grep -q 'historique MapReduce émulé' && break; sleep 1; done
docker logs "smoke-yb-$$" 2>&1 | grep -q "écoute sur 0.0.0.0:8032" && pass "RM émulé sur 8032" || ko "RM émulé"
docker logs "smoke-yb-$$" 2>&1 | grep -q "écoute sur 0.0.0.0:10020" && pass "historique émulé sur 10020" || ko "historique"
out=$(docker run --rm --network "$NET" "${PSA[@]}" "${RO[@]}" "$IMAGE" sh -c \
  'mkdir -p /tmp/c && printf "<configuration><property><name>yarn.resourcemanager.address</name><value>yb:8032</value></property></configuration>" > /tmp/c/yarn-site.xml && HADOOP_CONF_DIR=/tmp/c yarn application -list 2>&1 || true')
echo "$out" | grep -q 'exige un jeton de pont' && pass "client sans jeton refusé (message nommé)" || { ko "refus sans jeton"; echo "$out" | tail -5; }

# sans clé : le pont écoute (pod sain) et refuse tout appel en le disant
docker rm -f "smoke-yb-$$" >/dev/null 2>&1
docker run -d --name "smoke-yb-$$" --network "$NET" --network-alias yb "${PSA[@]}" "${RO[@]}" \
  -e GRAAL_API_INTERNAL_URL=http://graal-api.invalid:8080 "$IMAGE" >/dev/null
for _ in $(seq 1 60); do docker logs "smoke-yb-$$" 2>&1 | grep -q 'historique MapReduce émulé' && break; sleep 1; done
out=$(docker run --rm --network "$NET" "${PSA[@]}" "${RO[@]}" "$IMAGE" sh -c \
  'mkdir -p /tmp/c && printf "<configuration><property><name>yarn.resourcemanager.address</name><value>yb:8032</value></property></configuration>" > /tmp/c/yarn-site.xml && HADOOP_CONF_DIR=/tmp/c yarn application -list 2>&1 || true')
echo "$out" | grep -q "pas configuré" && pass "sans clé : à l'écoute, chaque appel refusé (message nommé)" || { ko "sans clé"; echo "$out" | tail -5; }

if [ "$fail" = 0 ]; then echo "SMOKE yarn-bridge OK"; else echo "SMOKE yarn-bridge ÉCHEC"; exit 1; fi
