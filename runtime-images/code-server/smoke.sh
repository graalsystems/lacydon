#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke code-server: simulated PSA restricted (--cap-drop=ALL, no-new-privileges, WITHOUT --user: we
# prove the DEFAULT identity of the image), read-only root (--read-only + tmpfs on
# /tmp, /workspace, HOME and /home/coder/projects, like the pod's emptyDirs), then:
#   1. uid:gid 10001:10001, tini, curl; no more NOPASSWD sudo rule, fixuid absent, shell-quote 1.11.0;
#   2. server started with the ENTRYPOINT and CMD of the image (command of §4.2): PID 1 = tini,
#      /healthz → 200, the editor page → 200, listening on 127.0.0.1:8080 only;
#   3. args of the legacy scheduler (`/home/coder/projects/ --auth none`, which replace CMD):
#      the server starts and listens on 127.0.0.1:8080, where the legacy oauth2-proxy relays.
# Usage: runtime-images/code-server/smoke.sh [image]   (default graal-rt-test/code-server:4.141.0)
set -euo pipefail

IMG="${1:-graal-rt-test/code-server:4.141.0}"
NAME="graal-rt-smoke-code-server-$$"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,mode=1777
    --tmpfs /workspace:rw,exec,mode=1777
    --tmpfs /home/coder:rw,exec,mode=1777
    --tmpfs /home/coder/projects:rw,exec,mode=1777)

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

# Starts the $NAME container (optional args = replaced CMD), waits for /healthz, checks PID 1 and
# listening on 127.0.0.1:8080 only.
serve() {
  docker rm -f "$NAME" >/dev/null 2>&1 || true
  docker run -d --name "$NAME" "${PSA[@]}" "${RO[@]}" "$IMG" "$@" >/dev/null
  local pid1 ready=0
  pid1=$(x cat /proc/1/comm)
  [ "$pid1" = tini ] || fail "PID 1 = $pid1, expected tini"
  echo "PID 1 = $pid1"
  for _ in $(seq 1 60); do
    if x curl -fsS -o /dev/null http://127.0.0.1:8080/healthz 2>/dev/null; then ready=1; break; fi
    sleep 2
  done
  [ "$ready" = 1 ] || fail "server not ready after 120 s"
  echo "/healthz : $(x curl -s -w ' HTTP %{http_code}' http://127.0.0.1:8080/healthz)"
  local L; L=$(listeners); echo "$L"
  grep -Eq '^(127\.0\.0\.1|\[::ffff:127\.0\.0\.1\]):8080$' <<<"$L" || fail "8080 not on 127.0.0.1"
  if grep -Eq '^(0\.0\.0\.0|\[::\]):8080$' <<<"$L"; then fail "8080 exposed beyond loopback"; fi
}

echo "== default identity (without --user)"
uid=$(docker run --rm "${PSA[@]}" --entrypoint id "$IMG" -u)
gid=$(docker run --rm "${PSA[@]}" --entrypoint id "$IMG" -g)
[ "$uid" = 10001 ] || fail "id -u = $uid, expected 10001"
[ "$gid" = 10001 ] || fail "id -g = $gid, expected 10001"
ep=$(docker image inspect -f '{{json .Config.Entrypoint}}' "$IMG")
[ "$ep" = '["/usr/bin/tini","-g","--","/usr/bin/code-server"]' ] || fail "ENTRYPOINT = $ep"
# set -e: a missing or broken curl (unseal init, §6.4) makes the smoke fail, not just print a message.
docker run --rm "${PSA[@]}" --entrypoint sh "$IMG" -c '
  set -e; id; curl --version >/dev/null; curl --version | head -1; /usr/bin/tini --version; echo "code-server $(code-server --version | head -1)"
  if [ -e /usr/local/bin/fixuid ]; then echo "fixuid still present" >&2; exit 1; fi; echo "fixuid: absent"; grep -q "\"version\": \"1.11.0\"" /usr/lib/code-server/lib/vscode/node_modules/shell-quote/package.json; echo "shell-quote 1.11.0"' \
  || fail "curl, tini or fixuid not as expected"
# Contents of /etc/sudoers.d (0750 root): readable by root only. Static read, which changes
# nothing about what the other steps prove (all without --user).
docker run --rm "${PSA[@]}" --user 0 --entrypoint sh "$IMG" -c \
  'if grep -rqsE "^[^#]*NOPASSWD" /etc/sudoers /etc/sudoers.d; then echo "NOPASSWD rule present" >&2; exit 1; fi; echo "sudo: no NOPASSWD rule"' \
  || fail "sudo NOPASSWD still present"

echo "== server: image ENTRYPOINT + CMD (read-only root)"
serve
page=$(x curl -sL -o /dev/null -w '%{http_code}' http://127.0.0.1:8080/)
[ "$page" = 200 ] || fail "editor page: HTTP $page"
echo "editor page: HTTP $page"

echo "== args of the legacy scheduler"
serve /home/coder/projects/ --auth none

echo "SMOKE code-server OK: uid 10001:10001, tini PID 1, RO root, without sudo or fixuid, 127.0.0.1:8080, HTTP 200 (§4.2 command and legacy args)"
