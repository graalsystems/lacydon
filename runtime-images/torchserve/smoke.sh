#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke torchserve — PSA restricted simulé (--cap-drop=ALL, no-new-privileges, SANS --user),
# racine en lecture seule (--read-only + tmpfs sur /tmp, /workspace et HOME, comme les
# emptyDir du pod), puis :
#   1. modèle minuscule : un nn.Linear figé à y = 2x + 1, exporté en TorchScript et
#      empaqueté en lin.mar (torch-model-archiver, avec un handler dérivé de BaseHandler)
#      dans un conteneur jetable, déposé dans un volume /models (rôle de l'init fetch-model) ;
#   2. commande par défaut : /ping "Healthy", inférence HTTP POST /predictions/lin
#      {"x": 10} -> 21.0 ; tout écoute sur 127.0.0.1.
# Usage : runtime-images/torchserve/smoke.sh [image]   (défaut graal-rt-test/torchserve:0.12.0)
set -euo pipefail

IMG="${1:-graal-rt-test/torchserve:0.12.0}"
NAME="graal-rt-smoke-torchserve-$$"
VOL="graal-rt-smoke-torchserve-$$"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,mode=1777
    --tmpfs /workspace:rw,exec,mode=1777
    --tmpfs /home/graal:rw,exec,mode=1777)

fail() { echo "ÉCHEC: $*" >&2; docker logs --tail 60 "$NAME" >&2 2>/dev/null || true; exit 1; }
cleanup() {
  docker rm -f "$NAME" >/dev/null 2>&1 || true
  docker volume rm "$VOL" >/dev/null 2>&1 || true
}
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

echo "== identité par défaut (sans --user)"
uid=$(docker run --rm "${PSA[@]}" "$IMG" id -u)
[ "$uid" = 10001 ] || fail "id -u = $uid, attendu 10001"
docker run --rm "${PSA[@]}" "$IMG" sh -c 'id; curl --version | head -1; test -x /usr/bin/tini && echo "tini: /usr/bin/tini"; java -version 2>&1 | head -1; python -c "import torch, ts; print(\"torch\", torch.__version__)"'

echo "== modèle minuscule empaqueté en .mar dans /models"
docker volume create "$VOL" >/dev/null
docker run --rm -i "${PSA[@]}" "${RO[@]}" -v "$VOL:/models" "$IMG" bash -euo pipefail -s <<'EOF'
cd /tmp
python - <<'PY'
import torch
m = torch.nn.Linear(1, 1)
with torch.no_grad():
    m.weight.fill_(2.0)
    m.bias.fill_(1.0)
torch.jit.script(m).save("/tmp/lin.pt")
PY
cat > /tmp/handler.py <<'PY'
import json

import torch
from ts.torch_handler.base_handler import BaseHandler


class LinHandler(BaseHandler):
    def preprocess(self, data):
        rows = []
        for row in data:
            body = row.get("body") or row.get("data")
            if isinstance(body, (bytes, bytearray)):
                body = body.decode()
            if isinstance(body, str):
                body = json.loads(body)
            rows.append([float(body["x"])])
        return torch.tensor(rows)

    def postprocess(self, out):
        return [float(v) for v in out.view(-1).tolist()]
PY
torch-model-archiver --model-name lin --version 1.0 --serialized-file /tmp/lin.pt \
  --handler /tmp/handler.py --export-path /models
ls -l /models
EOF

echo "== démarrage, commande par défaut (racine en lecture seule)"
docker run -d --name "$NAME" "${PSA[@]}" "${RO[@]}" -v "$VOL:/models:ro" "$IMG" >/dev/null
pid1=$(x cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1, attendu tini"
echo "PID 1 = $pid1"

for _ in $(seq 1 90); do
  if x curl -fsS http://127.0.0.1:8081/models/lin 2>/dev/null | grep -q '"status": *"READY"'; then
    ready=1; break
  fi
  sleep 2
done
[ "${ready:-0}" = 1 ] || fail "modèle non prêt après 180 s"
echo "/ping : $(x curl -fsS http://127.0.0.1:8080/ping | tr -d ' \n')"

echo "== inférence HTTP"
pred=$(x curl -fsS -H 'Content-Type: application/json' -d '{"x": 10}' http://127.0.0.1:8080/predictions/lin | tr -d ' \n')
echo "x=10 -> $pred"
[ "$pred" = 21.0 ] || fail "prédiction '$pred', attendu 21.0"

echo "== écoute"
L=$(listeners); echo "$L"
if grep -Ev '^(127\.0\.0\.1|\[::ffff:127\.0\.0\.1\]|\[::1\]):' <<<"$L" | grep -q .; then
  fail "port ouvert hors loopback : $(grep -Ev '^(127\.0\.0\.1|\[::ffff:127\.0\.0\.1\]|\[::1\]):' <<<"$L" | tr '\n' ' ')"
fi

echo "OK torchserve : uid 10001, tini PID 1, racine RO, tout sur 127.0.0.1, inférence 2x+1 (x=10) = $pred"
