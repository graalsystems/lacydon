#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# metabase smoke — simulated PSA restricted (--cap-drop=ALL, no-new-privileges, WITHOUT --user),
# read-only root (--read-only + tmpfs on /tmp, /workspace and HOME, like the
# pod’s emptyDir volumes), then:
#   1. default command, /api/health returns {"status":"ok"} (HTTP 200), listening on
#      127.0.0.1:3000 only;
#   2. bootstrap of the local account (§4.2): setup token read from /api/session/properties,
#      POST /api/setup with a throwaway password, then /api/user/current with the session.
# Usage: runtime-images/metabase/smoke.sh [image]   (default graal-rt-test/metabase:0.63.18.2)
set -euo pipefail

IMG="${1:-graal-rt-test/metabase:0.63.18.2}"
NAME="graal-rt-smoke-metabase-$$"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,mode=1777
    --tmpfs /workspace:rw,exec,mode=1777
    --tmpfs /home/graal:rw,exec,mode=1777)
BASE=http://127.0.0.1:3000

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

echo "== startup, default command (read-only root)"
docker run -d --name "$NAME" "${PSA[@]}" "${RO[@]}" "$IMG" >/dev/null
pid1=$(x cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1, expected tini"
echo "PID 1 = $pid1"

for _ in $(seq 1 120); do
  if x curl -fsS "$BASE/api/health" 2>/dev/null | grep -q '"ok"'; then ready=1; break; fi
  sleep 3
done
[ "${ready:-0}" = 1 ] || fail "server not ready after 360 s"
echo "/api/health : $(x curl -s -w ' (HTTP %{http_code})' "$BASE/api/health")"

echo "== listening"
L=$(listeners); echo "$L"
grep -Eqx '(127\.0\.0\.1|\[::ffff:127\.0\.0\.1\]):3000' <<<"$L" || fail "3000 not on 127.0.0.1"
if grep -Eq '^(0\.0\.0\.0|\[::\]):3000$' <<<"$L"; then fail "3000 exposed beyond loopback"; fi

echo "== bootstrap of the local account (/api/setup)"
token=$(x curl -fsS "$BASE/api/session/properties" | sed -n 's/.*"setup-token":"\([^"]*\)".*/\1/p')
[ -n "$token" ] || fail "no setup-token"
pw="Smk-$(od -An -N12 -tx1 /dev/urandom | tr -d ' \n')"
sess=$(x curl -fsS -H 'Content-Type: application/json' -X POST "$BASE/api/setup" \
  -d "{\"token\":\"$token\",\"user\":{\"email\":\"alice@example.invalid\",\"first_name\":\"Alice\",\"last_name\":\"Smoke\",\"password\":\"$pw\",\"site_name\":\"smoke\"},\"prefs\":{\"site_name\":\"smoke\",\"allow_tracking\":false}}" \
  | sed -n 's/.*"id":"\([^"]*\)".*/\1/p')
[ -n "$sess" ] || fail "setup without a session"
me=$(x curl -fsS -H "X-Metabase-Session: $sess" "$BASE/api/user/current")
grep -q '"email":"alice@example.invalid"' <<<"$me" || fail "unexpected current user"
echo "local account created, session opened for alice@example.invalid"

echo "OK metabase: uid 10001, tini PID 1, RO root, 127.0.0.1:3000, /api/health ok, local account bootstrapped"
