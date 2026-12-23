#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# mlserver smoke — simulated PSA restricted (--cap-drop=ALL, no-new-privileges, WITHOUT --user),
# read-only root (--read-only + tmpfs on /tmp, /workspace and HOME, like the
# pod’s emptyDir volumes), then: a tiny sklearn model (y = 2x + 1) is trained in a
# throwaway container and uploaded into a /models volume (role of the fetch-model init), the
# server starts with the image’s DEFAULT command (`mlserver start /models`), and
# an HTTP V2 inference must return 21 for x = 10. Also verifies that the server listens
# only on 127.0.0.1 (§4.3).
# Usage: runtime-images/mlserver/smoke.sh [image]   (default graal-rt-test/mlserver:1.7.1)
set -euo pipefail

IMG="${1:-graal-rt-test/mlserver:1.7.1}"
NAME="graal-rt-smoke-mlserver-$$"
VOL="graal-rt-smoke-mlserver-$$"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,mode=1777
    --tmpfs /workspace:rw,exec,mode=1777
    --tmpfs /home/graal:rw,exec,mode=1777)

fail() { echo "FAILED: $*" >&2; docker logs --tail 40 "$NAME" >&2 2>/dev/null || true; exit 1; }
cleanup() {
  docker rm -f "$NAME" >/dev/null 2>&1 || true
  docker volume rm "$VOL" >/dev/null 2>&1 || true
}
trap cleanup EXIT

# Listening TCP sockets in the container, decoded from /proc/net/tcp{,6}.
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
docker run --rm "${PSA[@]}" "$IMG" sh -c 'id; curl --version | head -1; test -x /usr/bin/tini && echo "tini: /usr/bin/tini"; mlserver --version'

echo "== tiny model (sklearn LinearRegression) uploaded into /models"
docker volume create "$VOL" >/dev/null
docker run --rm -i "${PSA[@]}" "${RO[@]}" -v "$VOL:/models" "$IMG" python3 - <<'EOF'
import json, os
import joblib
from sklearn.linear_model import LinearRegression

model = LinearRegression().fit([[0], [1], [2], [3]], [1, 3, 5, 7])
os.makedirs("/models/lin", exist_ok=True)
joblib.dump(model, "/models/lin/model.joblib")
with open("/models/lin/model-settings.json", "w") as f:
    json.dump({"name": "lin", "implementation": "mlserver_sklearn.SKLearnModel",
               "parameters": {"uri": "./model.joblib", "version": "v1"}}, f)
print("model written")
EOF

echo "== startup with the default command (read-only root)"
docker run -d --name "$NAME" "${PSA[@]}" "${RO[@]}" -v "$VOL:/models:ro" "$IMG" >/dev/null
pid1=$(docker exec "$NAME" cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1, expected tini"
echo "PID 1 = $pid1"

for _ in $(seq 1 60); do
  if docker exec "$NAME" curl -fsS -o /dev/null http://127.0.0.1:8080/v2/health/ready 2>/dev/null; then
    ready=1; break
  fi
  sleep 2
done
[ "${ready:-0}" = 1 ] || fail "server not ready after 120 s"

echo "== listening"
L=$(listeners); echo "$L"
grep -qx '127.0.0.1:8080' <<<"$L" || fail "8080 not on 127.0.0.1"
if grep -Eq '^(0\.0\.0\.0|\[::\]):(8080|8081)$' <<<"$L"; then fail "8080/8081 exposed beyond loopback"; fi

echo "== HTTP V2 inference"
resp=$(docker exec "$NAME" curl -fsS -H 'Content-Type: application/json' \
  -d '{"inputs":[{"name":"x","shape":[1,1],"datatype":"FP64","data":[10]}]}' \
  http://127.0.0.1:8080/v2/models/lin/infer)
echo "$resp"
pred=$(printf '%s' "$resp" | docker exec -i "$NAME" python3 -c \
  'import json,sys; print(round(json.load(sys.stdin)["outputs"][0]["data"][0], 6))')
[ "$pred" = 21.0 ] || fail "prediction $pred, expected 21.0"

echo "OK mlserver: uid 10001, tini PID 1, RO root, listening on 127.0.0.1, V2 inference = $pred"
