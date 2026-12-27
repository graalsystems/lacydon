#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — yarn-bridge, under a simulated PSA restricted constraint (cap-drop ALL, no-new-privileges, without --user).
#
#   runtime-images/yarn-bridge/smoke.sh [image]      (default: graal-rt-test/yarn-bridge:1.0.0)
#
# Verifies: identity 10001, tini as PID 1, curl, Hadoop 3.4.3; a key that is too short prevents startup (code 2);
# with a key, it listens on 8032 (RM) and 10020 (history) on a frozen rootfs; a stock Hadoop client WITHOUT
# a token is refused with an explicit message (AccessControlException), never served in SIMPLE.
set -euo pipefail
IMAGE="${1:-graal-rt-test/yarn-bridge:1.0.0}"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only --tmpfs /tmp:rw,exec,nosuid,mode=1777 --tmpfs /home/graal:rw,exec,nosuid,mode=1777)
NET="smoke-yarn-$$"
fail=0
pass() { printf 'PASS  %s\n' "$1"; }
ko()   { printf 'FAIL  %s\n' "$1"; fail=1; }
expect() { if [ "$2" = "$3" ]; then pass "$1 = $3"; else ko "$1: expected [$2], got [$3]"; fi; }
cleanup() { docker rm -f "smoke-yb-$$" >/dev/null 2>&1 || true; docker network rm "$NET" >/dev/null 2>&1 || true; }
trap cleanup EXIT

expect "uid" "10001" "$(docker run --rm "${PSA[@]}" "$IMAGE" id -u)"
expect "PID 1" "tini" "$(docker run --rm "${PSA[@]}" "$IMAGE" sh -c 'cat /proc/1/comm')"
docker run --rm "${PSA[@]}" "$IMAGE" sh -c 'set -e; curl --version | head -1' >/dev/null && pass "curl" || ko "curl"
expect "hadoop" "Hadoop 3.4.3" "$(docker run --rm "${PSA[@]}" "$IMAGE" sh -c 'hadoop version 2>/dev/null | head -1')"
expect "python (PySpark on YARN)" "3.11" "$(docker run --rm "${PSA[@]}" "$IMAGE" python3 -c 'import sys; print("%d.%d" % sys.version_info[:2])')"
rc=0; docker run --rm "${PSA[@]}" "${RO[@]}" -e GRAAL_YARN_TOKEN_KEY=short -e GRAAL_API_INTERNAL_URL=http://x "$IMAGE" >/dev/null 2>&1 || rc=$?
expect "key too short: the bridge refuses to start" "2" "$rc"

docker network create "$NET" >/dev/null
KEY="$(head -c 48 /dev/urandom | base64 | tr -d '/+=' | head -c 48)"
docker run -d --name "smoke-yb-$$" --network "$NET" --network-alias yb "${PSA[@]}" "${RO[@]}" \
  -e GRAAL_YARN_TOKEN_KEY="$KEY" -e GRAAL_API_INTERNAL_URL=http://graal-api.invalid:8080 "$IMAGE" >/dev/null
for _ in $(seq 1 60); do docker logs "smoke-yb-$$" 2>&1 | grep 'emulated MapReduce history' >/dev/null && break; sleep 1; done
docker logs "smoke-yb-$$" 2>&1 | grep "listening on 0.0.0.0:8032" >/dev/null && pass "emulated RM on 8032" || ko "emulated RM"
docker logs "smoke-yb-$$" 2>&1 | grep "listening on 0.0.0.0:10020" >/dev/null && pass "emulated history on 10020" || ko "history"
out=$(docker run --rm --network "$NET" "${PSA[@]}" "${RO[@]}" "$IMAGE" sh -c \
  'mkdir -p /tmp/c && printf "<configuration><property><name>yarn.resourcemanager.address</name><value>yb:8032</value></property></configuration>" > /tmp/c/yarn-site.xml && HADOOP_CONF_DIR=/tmp/c yarn application -list 2>&1 || true')
echo "$out" | grep -q 'requires a bridge token' && pass "client without a token refused (explicit message)" || { ko "refusal without a token"; echo "$out" | tail -5; }

# without a key: the bridge listens (healthy pod) and refuses every call, saying so
docker rm -f "smoke-yb-$$" >/dev/null 2>&1
docker run -d --name "smoke-yb-$$" --network "$NET" --network-alias yb "${PSA[@]}" "${RO[@]}" \
  -e GRAAL_API_INTERNAL_URL=http://graal-api.invalid:8080 "$IMAGE" >/dev/null
for _ in $(seq 1 60); do docker logs "smoke-yb-$$" 2>&1 | grep 'emulated MapReduce history' >/dev/null && break; sleep 1; done
out=$(docker run --rm --network "$NET" "${PSA[@]}" "${RO[@]}" "$IMAGE" sh -c \
  'mkdir -p /tmp/c && printf "<configuration><property><name>yarn.resourcemanager.address</name><value>yb:8032</value></property></configuration>" > /tmp/c/yarn-site.xml && HADOOP_CONF_DIR=/tmp/c yarn application -list 2>&1 || true')
echo "$out" | grep -q "not configured" && pass "without a key: listening, every call refused (explicit message)" || { ko "without a key"; echo "$out" | tail -5; }

if [ "$fail" = 0 ]; then echo "SMOKE yarn-bridge OK"; else echo "SMOKE yarn-bridge FAILED"; exit 1; fi
