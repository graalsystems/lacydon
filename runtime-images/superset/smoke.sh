#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# superset smoke — simulated PSA restricted (--cap-drop=ALL, no-new-privileges, WITHOUT --user),
# read-only root (--read-only + tmpfs on /tmp, /workspace and HOME, like the
# pod’s emptyDir volumes), then:
#   1. default command (db upgrade, init, gunicorn), /health answers 200, listening on
#      127.0.0.1:8088 only; no SUPERSET_SECRET_KEY provided (generated at startup);
#   2. identity by header (§4.2): /login/ with X-Graal-User: alice opens a session,
#      /api/v1/me/ returns alice; without the header, /api/v1/me/ returns 401.
# Usage: runtime-images/superset/smoke.sh [image]   (default graal-rt-test/superset:6.1.0)
set -euo pipefail

IMG="${1:-graal-rt-test/superset:6.1.0}"
NAME="graal-rt-smoke-superset-$$"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,mode=1777
    --tmpfs /workspace:rw,exec,mode=1777
    --tmpfs /home/graal:rw,exec,mode=1777)
BASE=http://127.0.0.1:8088

fail() { echo "FAILED: $*" >&2; docker logs --tail 40 "$NAME" >&2 2>/dev/null || true; exit 1; }
cleanup() { docker rm -f "$NAME" >/dev/null 2>&1 || true; }
trap cleanup EXIT
x() { docker exec "$NAME" "$@"; }

listeners() {
  docker exec "$NAME" sh -c 'cat /proc/net/tcp /proc/net/tcp6 2>/dev/null' \
    | awk '$4 == "0A" { print $2 }' | sort -u | while IFS=: read -r ip port; do
      p=$((16#$port))
      case ${#ip} in
        8) a="$((16#${ip:6:2})).$((16#${ip:4:2})).$((16#${ip:2:2})).$((16#${ip:0:2}))" ;;
        *) case $ip in
             00000000000000000000000000000000) a="[::]" ;;
             00000000000000000000000001000000) a="[::1]" ;;
             0000000000000000FFFF00000100007F) a="[::ffff:127.0.0.1]" ;;
             *) a="[$ip]" ;;
           esac ;;
      esac
      echo "$a:$p"
    done
}

echo "== default identity (without --user)"
uid=$(docker run --rm "${PSA[@]}" "$IMG" id -u)
[ "$uid" = 10001 ] || fail "id -u = $uid, expected 10001"
# set -e: a missing or broken curl (unseal init, §6.4) makes the smoke fail, not just print a message.
docker run --rm "${PSA[@]}" "$IMG" sh -c 'set -e; id; curl --version >/dev/null; curl --version | head -1; test -x /usr/bin/tini; echo "tini: /usr/bin/tini"' || fail "curl or tini missing"

echo "== startup, default command (read-only root, no SECRET_KEY provided)"
docker run -d --name "$NAME" "${PSA[@]}" "${RO[@]}" "$IMG" >/dev/null
pid1=$(x cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1, expected tini"
echo "PID 1 = $pid1"

for _ in $(seq 1 90); do
  if x curl -fsS -o /dev/null "$BASE/health" 2>/dev/null; then ready=1; break; fi
  sleep 2
done
[ "${ready:-0}" = 1 ] || fail "server not ready after 180 s"
echo "/health : $(x curl -s -w ' (HTTP %{http_code})' "$BASE/health")"

echo "== listening"
L=$(listeners); echo "$L"
grep -qx '127.0.0.1:8088' <<<"$L" || fail "8088 not on 127.0.0.1"
if grep -Eq '^(0\.0\.0\.0|\[::\]):8088$' <<<"$L"; then fail "8088 exposed beyond loopback"; fi

echo "== identity by header (AUTH_REMOTE_USER)"
anon=$(x curl -s -o /dev/null -w '%{http_code}' "$BASE/api/v1/me/")
[ "$anon" = 401 ] || fail "/api/v1/me/ without identity = $anon, expected 401"
x curl -s -o /dev/null -c /tmp/cj -H 'X-Graal-User: alice' "$BASE/login/"
me=$(x curl -s -b /tmp/cj -H 'X-Graal-User: alice' "$BASE/api/v1/me/")
echo "$me"
grep -q '"username": *"alice"' <<<"$me" || fail "alice session not opened"

echo "OK superset: uid 10001, tini PID 1, RO root, 127.0.0.1:8088, /health 200, AUTH_REMOTE_USER (401 without header, alice with)"
