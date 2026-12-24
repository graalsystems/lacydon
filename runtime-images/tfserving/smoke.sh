#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# tfserving smoke — simulated PSA restricted (--cap-drop=ALL, no-new-privileges, WITHOUT --user),
# read-only root (--read-only + tmpfs on /tmp, /workspace and HOME, like the
# pod’s emptyDir volumes), then:
#   1. upstream test model `saved_model_half_plus_two_cpu` (y = x/2 + 2), fetched from
#      the tensorflow/serving repository at the commit of tag 2.20.0 and verified by sha256, mounted
#      read-only under /models/half_plus_two (role of the fetch-model init);
#   2. default command with MODEL_NAME=half_plus_two: model AVAILABLE, REST
#      prediction [1, 2, 5] -> [2.5, 3.0, 4.5];
#   3. listening: REST on 8080 (0.0.0.0, for lack of an address option), no TCP gRPC.
# Usage: runtime-images/tfserving/smoke.sh [image]   (default graal-rt-test/tfserving:2.20.0)
set -euo pipefail

IMG="${1:-graal-rt-test/tfserving:2.20.0}"
NAME="graal-rt-smoke-tfserving-$$"
W=$(mktemp -d)
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,mode=1777
    --tmpfs /workspace:rw,exec,mode=1777
    --tmpfs /home/graal:rw,exec,mode=1777)
# tensorflow/serving, tag 2.20.0 = commit bc7e9d2b9a419294c4526e293c2df8727b0d3116
SRC=https://raw.githubusercontent.com/tensorflow/serving/bc7e9d2b9a419294c4526e293c2df8727b0d3116/tensorflow_serving/servables/tensorflow/testdata/saved_model_half_plus_two_cpu/00000123
MODEL_FILES=(
  "e233fdf986e74feba2329fd68f5fc18ebbde977a35e32080eb81a9a19ce0e02f saved_model.pb"
  "00185e5097160bd18bab7d6bd641cd1d81a54dd83086d48069d3687b6c71a17a variables/variables.data-00000-of-00001"
  "1cded4ed5eab13961b20ac906f3a72583d5d9fd3996023310c3463583b3b1a62 variables/variables.index"
)

fail() { echo "FAILED: $*" >&2; docker logs --tail 40 "$NAME" >&2 2>/dev/null || true; exit 1; }
cleanup() { docker rm -f "$NAME" >/dev/null 2>&1 || true; rm -rf "$W"; }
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

echo "== test model (sha256 verified)"
M="$W/half_plus_two/00000123"
for entry in "${MODEL_FILES[@]}"; do
  sum=${entry%% *}; f=${entry#* }
  mkdir -p "$M/$(dirname "$f")"
  curl -fsSL -o "$M/$f" "$SRC/$f"
  echo "$sum  $M/$f" | sha256sum -c --quiet - || fail "sha256 of $f"
done
chmod -R a+rX "$W"
echo "3 files verified"

echo "== default identity (without --user)"
uid=$(docker run --rm "${PSA[@]}" "$IMG" id -u)
[ "$uid" = 10001 ] || fail "id -u = $uid, expected 10001"
docker run --rm "${PSA[@]}" "$IMG" sh -c 'id; curl --version | head -1; test -x /usr/bin/tini && echo "tini: /usr/bin/tini"'

echo "== startup, default command (read-only root)"
docker run -d --name "$NAME" "${PSA[@]}" "${RO[@]}" \
  -e MODEL_NAME=half_plus_two -v "$W/half_plus_two:/models/half_plus_two:ro" "$IMG" >/dev/null
pid1=$(x cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1, expected tini"
echo "PID 1 = $pid1"

for _ in $(seq 1 60); do
  if x curl -fsS http://127.0.0.1:8080/v1/models/half_plus_two 2>/dev/null | grep -q AVAILABLE; then
    ready=1; break
  fi
  sleep 2
done
[ "${ready:-0}" = 1 ] || fail "model not available after 120 s"

echo "== REST prediction"
resp=$(x curl -fsS -d '{"instances":[1.0,2.0,5.0]}' http://127.0.0.1:8080/v1/models/half_plus_two:predict)
echo "$resp"
tr -d ' \n' <<<"$resp" | grep -q '"predictions":\[2.5,3.0,4.5\]' || fail "unexpected predictions"

echo "== listening"
L=$(listeners); echo "$L"
grep -Eqx '(0\.0\.0\.0|\[::\]):8080' <<<"$L" || fail "REST 8080 missing"
if grep -q ':8500$' <<<"$L"; then fail "gRPC TCP 8500 open"; fi
x test -S /tmp/tfserving-grpc.sock || fail "gRPC socket missing"

echo "OK tfserving: uid 10001, tini PID 1, RO root, prediction [2.5, 3.0, 4.5], REST 8080 (0.0.0.0, no address option), gRPC on a UNIX socket"
