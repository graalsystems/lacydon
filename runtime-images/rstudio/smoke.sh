#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# rstudio smoke — simulated PSA restricted (--cap-drop=ALL, no-new-privileges, WITHOUT --user),
# read-only root (--read-only + tmpfs on /tmp, /workspace and HOME, like the
# pod’s emptyDir volumes), then:
#   1. real R computation: Rscript -e 'cat(6*7)' -> 42;
#   2. rserver started NON-ROOT with the default command, HTTP on 127.0.0.1:8787
#      only;
#   3. NEVER without authentication (ADR 0028): without GRAAL_TOOL_CREDENTIAL the container refuses
#      to start; GET / redirects to the login; a wrong password is rejected;
#   4. login with the credential (as graal-api does), then client_init RPC; an rsession must
#      run under uid 10001 (no identity change possible).
# Usage: runtime-images/rstudio/smoke.sh [image]   (default graal-rt-test/rstudio:4.6.1)
set -euo pipefail

IMG="${1:-graal-rt-test/rstudio:4.6.1}"
NAME="graal-rt-smoke-rstudio-$$"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,mode=1777
    --tmpfs /workspace:rw,exec,mode=1777
    --tmpfs /home/graal:rw,exec,mode=1777)
BASE=http://127.0.0.1:8787
# rserver redirects any client it does not recognize as a browser to
# /unsupported_browser.htm, without setting any cookie (measured on 2026-09-28: this is what
# made step 3 fail with the default curl agent). guard forwards the agent of the
# real browser; the smoke presents one.
UA='Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0 Safari/537.36'

fail() { echo "FAILED: $*" >&2; docker logs --tail 60 "$NAME" >&2 2>/dev/null || true; exit 1; }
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

echo "== default identity (without --user) and R computation"
uid=$(docker run --rm "${PSA[@]}" "$IMG" id -u)
[ "$uid" = 10001 ] || fail "id -u = $uid, expected 10001"
docker run --rm "${PSA[@]}" "$IMG" sh -c 'id; curl --version | head -1; test -x /usr/bin/tini && echo "tini: /usr/bin/tini"; /usr/lib/rstudio-server/bin/rserver --version 2>/dev/null | head -1'
r=$(docker run --rm "${PSA[@]}" "${RO[@]}" "$IMG" Rscript -e 'cat(6*7)')
[ "$r" = 42 ] || fail "Rscript a render '$r'"
echo "Rscript -> $r"

echo "== non-root rserver startup, default command (read-only root)"
echo "== without credential: refusal to start"
if docker run --rm "${PSA[@]}" "${RO[@]}" "$IMG" >/dev/null 2>&1; then fail "rserver started without GRAAL_TOOL_CREDENTIAL"; fi
echo "refused"
CRED=$(od -An -N32 -tx1 /dev/urandom | tr -d ' \n')
docker run -d --name "$NAME" "${PSA[@]}" "${RO[@]}" -e GRAAL_TOOL_CREDENTIAL="$CRED" "$IMG" >/dev/null
pid1=$(x cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1, expected tini"
echo "PID 1 = $pid1"

for _ in $(seq 1 60); do
  c=$(x curl -s -A "$UA" -o /dev/null -w '%{http_code}' "$BASE/" 2>/dev/null || true)
  case "$c" in 200|302) ready=1; break ;; esac
  sleep 2
done
[ "${ready:-0}" = 1 ] || fail "rserver does not answer after 120 s"
echo "GET / : HTTP $c"

echo "== listening"
L=$(listeners); echo "$L"
grep -Eqx '(127\.0\.0\.1|\[::ffff:127\.0\.0\.1\]):8787' <<<"$L" || fail "8787 not on 127.0.0.1"
if grep -Eq '^(0\.0\.0\.0|\[::\]):8787$' <<<"$L"; then fail "8787 exposed beyond loopback"; fi

echo "== authentication required"
loc=$(x curl -s -A "$UA" -o /dev/null -w '%{redirect_url}' "$BASE/")
case "$loc" in *auth-sign-in*) echo "GET / -> login" ;; *) fail "GET / without a session does not redirect to the login ($loc)" ;; esac
# The form requires the CSRF token set by the login page (rs-csrf-token cookie).
signin() {
  x rm -f "$1"
  x curl -s -A "$UA" -o /dev/null -c "$1" "$BASE/auth-sign-in?appUri=%2F"
  local token; token=$(x awk '$6 == "rs-csrf-token" { print $7 }' "$1")
  x curl -s -A "$UA" -o /dev/null -w '%{redirect_url}' -b "$1" -c "$1" -X POST "$BASE/auth-do-sign-in" \
    --data-urlencode "username=graal" --data-urlencode "password=$2" --data-urlencode "persist=0" \
    --data-urlencode "appUri=/" --data-urlencode "rs-csrf-token=$token"
}
bad=$(signin /tmp/cj-bad faux)
case "$bad" in *error=*) echo "wrong password rejected" ;; *) fail "wrong password accepted ($bad)" ;; esac
echo "== login with the credential, then session (client_init RPC)"
good=$(signin /tmp/cj "$CRED")
case "$good" in *error=*|*auth-sign-in*) fail "login refused with the right credential ($good)" ;; esac
x curl -s -A "$UA" -L -o /dev/null -c /tmp/cj -b /tmp/cj "$BASE/"
csrf=$(x awk '$6 == "rs-csrf-token" { print $7 }' /tmp/cj)
[ -n "$csrf" ] || fail "no rs-csrf-token cookie"
init=$(x curl -s -A "$UA" -b /tmp/cj -c /tmp/cj -H "X-RS-CSRF-Token: $csrf" -H 'Content-Type: application/json' \
  -d '{"method":"client_init","params":[],"clientId":"33e600bb-c1b1-46bf-b562-ab5cba070b0e","clientVersion":""}' \
  -w ' HTTP %{http_code}' "$BASE/rpc/client_init")
echo "client_init : ${init: -8}"
[ "${init: -3}" = 200 ] || fail "client_init a render ${init: -8}"
# 200 is not enough: a refusal also returns 200, with a JSON-RPC error.
case "$init" in *'"error"'*) fail "client_init refused: ${init:0:120}" ;; esac
# `; true`: the loop returns the code of the LAST /proc test (1 if that process is not an
# rsession); under pipefail, this made the smoke exit even though the rsession had been found.
# The verdict remains the comparison of $sess below.
for _ in $(seq 1 30); do
  sess=$(x sh -c 'for p in /proc/[0-9]*; do [ "$(cat $p/comm 2>/dev/null)" = rsession ] && awk "/^Uid:/ {print \$2}" $p/status; done; true' | head -1)
  [ -n "$sess" ] && break
  sleep 2
done
[ "${sess:-}" = 10001 ] || fail "no rsession under uid 10001 (found '${sess:-}')"
echo "rsession running, uid $sess"
echo "== the credential is not in the environment of the R session"
leak=$(x sh -c 'for p in /proc/[0-9]*; do [ "$(cat $p/comm 2>/dev/null)" = rsession ] && tr "\0" "\n" < $p/environ | grep -c GRAAL_TOOL_CREDENTIAL; done; true' | head -1)
[ "${leak:-0}" = 0 ] || fail "GRAAL_TOOL_CREDENTIAL visible in the rsession environment"
echo "absent"
echo "== an --auth-* option is rejected"
if docker run --rm "${PSA[@]}" "${RO[@]}" -e GRAAL_TOOL_CREDENTIAL="$CRED" "$IMG" /usr/local/bin/graal-rstudio-start --auth-none=1 >/dev/null 2>&1; then
  fail "graal-rstudio-start accepted --auth-none=1"
fi
echo "rejected"

echo "OK rstudio: uid 10001, tini PID 1, RO root, R computes, non-root rserver on 127.0.0.1:8787, authentication required, rsession uid 10001"
