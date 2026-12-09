#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke mlserver — PSA restricted simulé (--cap-drop=ALL, no-new-privileges, SANS --user),
# racine en lecture seule (--read-only + tmpfs sur /tmp, /workspace et HOME, comme les
# emptyDir du pod), puis : un modèle sklearn minuscule (y = 2x + 1) est entraîné dans un
# conteneur jetable et déposé dans un volume /models (rôle de l'init fetch-model), le
# serveur démarre avec la commande PAR DÉFAUT de l'image (`mlserver start /models`), et
# une inférence HTTP V2 doit rendre 21 pour x = 10. Vérifie aussi que le serveur n'écoute
# que sur 127.0.0.1 (§4.3).
# Usage : runtime-images/mlserver/smoke.sh [image]   (défaut graal-rt-test/mlserver:1.7.1)
set -euo pipefail

IMG="${1:-graal-rt-test/mlserver:1.7.1}"
NAME="graal-rt-smoke-mlserver-$$"
VOL="graal-rt-smoke-mlserver-$$"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,mode=1777
    --tmpfs /workspace:rw,exec,mode=1777
    --tmpfs /home/graal:rw,exec,mode=1777)

fail() { echo "ÉCHEC: $*" >&2; docker logs --tail 40 "$NAME" >&2 2>/dev/null || true; exit 1; }
cleanup() {
  docker rm -f "$NAME" >/dev/null 2>&1 || true
  docker volume rm "$VOL" >/dev/null 2>&1 || true
}
trap cleanup EXIT

# Sockets TCP en écoute dans le conteneur, décodés depuis /proc/net/tcp{,6}.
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

echo "== identité par défaut (sans --user)"
uid=$(docker run --rm "${PSA[@]}" "$IMG" id -u)
[ "$uid" = 10001 ] || fail "id -u = $uid, attendu 10001"
docker run --rm "${PSA[@]}" "$IMG" sh -c 'id; curl --version | head -1; test -x /usr/bin/tini && echo "tini: /usr/bin/tini"; mlserver --version'

echo "== modèle minuscule (sklearn LinearRegression) déposé dans /models"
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
print("modèle écrit")
EOF

echo "== démarrage avec la commande par défaut (racine en lecture seule)"
docker run -d --name "$NAME" "${PSA[@]}" "${RO[@]}" -v "$VOL:/models:ro" "$IMG" >/dev/null
pid1=$(docker exec "$NAME" cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1, attendu tini"
echo "PID 1 = $pid1"

for _ in $(seq 1 60); do
  if docker exec "$NAME" curl -fsS -o /dev/null http://127.0.0.1:8080/v2/health/ready 2>/dev/null; then
    ready=1; break
  fi
  sleep 2
done
[ "${ready:-0}" = 1 ] || fail "serveur non prêt après 120 s"

echo "== écoute"
L=$(listeners); echo "$L"
grep -qx '127.0.0.1:8080' <<<"$L" || fail "8080 pas sur 127.0.0.1"
if grep -Eq '^(0\.0\.0\.0|\[::\]):(8080|8081)$' <<<"$L"; then fail "8080/8081 exposés hors loopback"; fi

echo "== inférence HTTP V2"
resp=$(docker exec "$NAME" curl -fsS -H 'Content-Type: application/json' \
  -d '{"inputs":[{"name":"x","shape":[1,1],"datatype":"FP64","data":[10]}]}' \
  http://127.0.0.1:8080/v2/models/lin/infer)
echo "$resp"
pred=$(printf '%s' "$resp" | docker exec -i "$NAME" python3 -c \
  'import json,sys; print(round(json.load(sys.stdin)["outputs"][0]["data"][0], 6))')
[ "$pred" = 21.0 ] || fail "prédiction $pred, attendu 21.0"

echo "OK mlserver : uid 10001, tini PID 1, racine RO, écoute 127.0.0.1, inférence V2 = $pred"
