#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# zeppelin smoke — simulated PSA restricted (--cap-drop=ALL, no-new-privileges, WITHOUT --user),
# read-only root (--read-only + tmpfs on /tmp, /workspace and HOME, like the
# pod’s emptyDir volumes), then:
#   1. default command, /api/version answers 200, server on 127.0.0.1:8080 only;
#   2. real computation through the REST API: a note, a %sh paragraph (echo $((6*7))) and a
#      %python paragraph (print(6*7)), run synchronously -> "42" each
#      (interpreters launched as local processes, local mode).
# Usage: runtime-images/zeppelin/smoke.sh [image]   (default graal-rt-test/zeppelin:0.12.1)
set -euo pipefail

IMG="${1:-graal-rt-test/zeppelin:0.12.1}"
NAME="graal-rt-smoke-zeppelin-$$"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,mode=1777
    --tmpfs /workspace:rw,exec,mode=1777
    --tmpfs /home/graal:rw,exec,mode=1777)
BASE=http://127.0.0.1:8080

fail() { echo "FAILED: $*" >&2; docker logs --tail 40 "$NAME" >&2 2>/dev/null || true; exit 1; }
cleanup() { docker rm -f "$NAME" >/dev/null 2>&1 || true; }
trap cleanup EXIT
x() { docker exec "$NAME" "$@"; }
xi() { docker exec -i "$NAME" "$@"; }
jget() { xi python3 -c "import json,sys; d=json.load(sys.stdin); print(eval(sys.argv[1]))" "$1"; }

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
docker run --rm "${PSA[@]}" "$IMG" sh -c 'id; curl --version | head -1; test -x /usr/bin/tini && echo "tini: /usr/bin/tini"; ls /opt/zeppelin/interpreter'

echo "== startup, default command (read-only root)"
docker run -d --name "$NAME" "${PSA[@]}" "${RO[@]}" "$IMG" >/dev/null
pid1=$(x cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1, expected tini"
echo "PID 1 = $pid1"

for _ in $(seq 1 90); do
  if x curl -fsS -o /dev/null "$BASE/api/version" 2>/dev/null; then ready=1; break; fi
  sleep 2
done
[ "${ready:-0}" = 1 ] || fail "server not ready after 180 s"
echo "/api/version : $(x curl -s -w ' (HTTP %{http_code})' "$BASE/api/version")"

echo "== real computation (note + %sh and %python paragraphs)"
note=$(x curl -fsS -X POST -H 'Content-Type: application/json' -d '{"name":"smoke"}' \
       "$BASE/api/notebook" | jget 'd["body"]')
run_para() { # $1 = paragraph text -> output
  local pid out
  pid=$(x curl -fsS -X POST -H 'Content-Type: application/json' \
        -d "$(printf '{"title":"smoke","text":%s}' "$(printf '%s' "$1" | xi python3 -c 'import json,sys; print(json.dumps(sys.stdin.read()))')")" \
        "$BASE/api/notebook/$note/paragraph" | jget 'd["body"]')
  out=$(x curl -sS -X POST "$BASE/api/notebook/run/$note/$pid")
  printf '%s' "$out" | jget 'd["body"]["code"] + ":" + "".join(m["data"] for m in d["body"].get("msg", [])).strip()'
}
r_sh=$(run_para '%sh echo $((6*7))')
r_py=$(run_para "%python print(6*7)")
echo "sh -> $r_sh ; python -> $r_py"
[ "$r_sh" = "SUCCESS:42" ] || fail "%sh a render '$r_sh'"
[ "$r_py" = "SUCCESS:42" ] || fail "%python a render '$r_py'"

echo "== listening"
L=$(listeners); echo "$L"
grep -Eqx '(127\.0\.0\.1|\[::ffff:127\.0\.0\.1\]):8080' <<<"$L" || fail "8080 not on 127.0.0.1"
if grep -Eq '^(0\.0\.0\.0|\[::\]):8080$' <<<"$L"; then fail "8080 exposed beyond loopback"; fi
# ALL listening sockets (server, Thrift event server, one Thrift server per
# interpreter, python’s py4j gateway), read AFTER the %sh and %python paragraphs, hence with
# interpreters alive: none must listen outside loopback — neither on [::] / 0.0.0.0,
# nor on the container IP (measured before the fix on 2026-09-28: 3 on [::], 1 on the IP).
# Read from /proc/net/tcp{,6}: the image has neither ss nor netstat.
n=$(wc -l <<<"$L")
[ "$n" -ge 4 ] || fail "only $n listening sockets: interpreters not started?"
outside=$(grep -Evx '(127\.0\.0\.1|\[::ffff:127\.0\.0\.1\]|\[::1\]):[0-9]+' <<<"$L" || true)
[ -z "$outside" ] || fail "sockets outside the loopback: $(tr '\n' ' ' <<<"$outside")"
echo "$n listening sockets, all on loopback"

echo "OK zeppelin: uid 10001, tini PID 1, RO root, 127.0.0.1:8080, %sh and %python = 42 locally, $n sockets all on loopback"
