#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — image ray, sous contrainte PSA restricted simulée
# (--cap-drop=ALL --security-opt=no-new-privileges) et SANS --user : c'est l'identité
# par défaut de l'image qui est vérifiée (uid/gid 10001).
# Usage : runtime-images/ray/smoke.sh [image]     (défaut : graal-rt-test/ray:2.58.0)
set -euo pipefail
IMG=${1:-graal-rt-test/ray:2.58.0}

PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
# /dev/shm en mémoire, comme le volume `shm` du §2.6 (magasin d'objets de Ray).
RUN=(docker run --rm -i "${PSA[@]}" --shm-size=512m)
RO=("${RUN[@]}" --read-only
    --tmpfs /tmp:rw,exec,nosuid,size=2g
    --tmpfs /workspace:rw,exec,nosuid,uid=10001,gid=10001,mode=0770)
step() { printf '\n== %s\n' "$*"; }
ok()   { printf '   OK  %s\n' "$*"; }
die()  { printf '   ÉCHEC  %s\n' "$*" >&2; exit 1; }
cid=""; trap '[ -n "$cid" ] && docker rm -f "$cid" >/dev/null 2>&1 || true' EXIT

step "identité par défaut (sans --user)"
ids=$("${RUN[@]}" "$IMG" sh -c 'echo "$(id -u):$(id -g)"')
[ "$ids" = "10001:10001" ] || die "uid:gid = $ids, attendu 10001:10001"
ok "uid:gid = $ids"

step "tini en PID 1, curl présent"
"${RUN[@]}" "$IMG" sh -c '[ "$(cat /proc/1/comm)" = tini ] || { echo "PID 1 = $(cat /proc/1/comm)"; exit 1; }
  /usr/bin/tini --version; curl --version | head -1' || die "tini/curl"
ok "PID 1 = tini"

step "commande du gabarit (§6.4) : tini -g -- /bin/sh …, code de sortie relayé"
rc=0; "${RUN[@]}" --entrypoint /usr/bin/tini "$IMG" -g -- /bin/sh -c 'exit 3' || rc=$?
[ "$rc" = 3 ] || die "code $rc, attendu 3"
ok "code 3 relayé"

step "SIGTERM relayé par tini (python sans gestionnaire)"
cid=$(docker run -d "${PSA[@]}" "$IMG" python3 -c 'import time; time.sleep(600)')
sleep 2; t0=$(date +%s%N); docker stop -t 10 "$cid" >/dev/null; t1=$(date +%s%N)
rc=$(docker inspect -f '{{.State.ExitCode}}' "$cid"); docker rm "$cid" >/dev/null; cid=""
ms=$(( (t1 - t0) / 1000000 ))
[ "$rc" = 143 ] && [ "$ms" -lt 5000 ] || die "code $rc en ${ms} ms (attendu 143, < 5 s)"
ok "arrêt en ${ms} ms, code 143"

# Calcul distribué en LOCAL (fiche §3.8, mode local) : ray.init() dans le conteneur,
# tâches distantes + acteur.
LOCAL_PY=$(cat <<'EOF'
import ray
ray.init(num_cpus=2, include_dashboard=False, object_store_memory=100 * 1024 * 1024)
@ray.remote
def sq(x): return x * x
@ray.remote
class Acc:
    def __init__(self): self.t = 0
    def add(self, v): self.t += v; return self.t
s = sum(ray.get([sq.remote(i) for i in range(100)]))
assert s == sum(i * i for i in range(100)), s
a = Acc.remote(); ray.get([a.add.remote(i) for i in range(10)])
assert ray.get(a.add.remote(0)) == 45
print(f"ray {ray.__version__} : {int(ray.cluster_resources()['CPU'])} CPU, somme des carrés {s}, acteur 45")
ray.shutdown()
EOF
)

step "mode local : ray.init(), 100 tâches + un acteur"
"${RUN[@]}" "$IMG" python3 - <<<"$LOCAL_PY" || die "ray local"
ok "calcul local"

# Mode distribué de la fiche §3.8 (tête + driver `ray job submit`) dans un conteneur :
# API de jobs et tableau de bord en HTTP, et code de sortie du driver (§12 : « Fin :
# code de sortie de ray job submit, à vérifier »).
DIST_SH=$(cat <<'EOF'
set -eu
ray start --head --port=6379 --dashboard-host=127.0.0.1 --dashboard-port=8265 \
  --num-cpus=2 --object-store-memory=100000000 --disable-usage-stats >/tmp/head.log 2>&1 \
  || { cat /tmp/head.log; exit 1; }
code=000
for i in $(seq 90); do
  code=$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:8265/api/version || true)
  [ "$code" = 200 ] && break; sleep 1
done
echo "API de jobs /api/version : HTTP $code ($(curl -s http://127.0.0.1:8265/api/version))"
[ "$code" = 200 ] || exit 1
mkdir -p /tmp/job
cat > /tmp/job/main.py <<'PY'
import ray
ray.init()
print("somme", sum(ray.get([ray.remote(lambda x: x * x).remote(i) for i in range(10)])))
PY
out=$(ray job submit --address http://127.0.0.1:8265 --working-dir /tmp/job -- python main.py 2>&1)
echo "$out" | grep -q "somme 285" || { echo "$out"; exit 1; }
echo "ray job submit (succès) : code 0, sortie 'somme 285'"
rc=0
ray job submit --address http://127.0.0.1:8265 -- python -c 'import sys; sys.exit(3)' >/tmp/fail.log 2>&1 || rc=$?
echo "ray job submit (job qui sort en 3) : code $rc"
[ "$rc" != 0 ] || { cat /tmp/fail.log; exit 1; }
ray stop >/dev/null 2>&1
EOF
)

step "mode distribué : ray start --head + ray job submit, API HTTP, codes de sortie"
"${RUN[@]}" "$IMG" sh -s <<<"$DIST_SH" || die "tête + job submit"
ok "tête, API HTTP 200, succès 0 / échec ≠ 0"

step "racine en lecture seule (/tmp et /workspace seuls inscriptibles)"
"${RO[@]}" "$IMG" python3 - <<<"$LOCAL_PY" || die "ray local en lecture seule"
ok "ray local en lecture seule"

# Catalogue Iceberg `graal` par le NOM (lot 0, 2026-10-19) : le module `graal` tel que le run l'écrit
# (backend/app/src/main/resources/templates/graal_catalog.py, monté en lecture seule), pyiceberg et son
# correctif, une table écrite puis relue par graal.read_table et par une tâche Ray (le worker importe
# `graal` par PYTHONPATH, comme dans le pod). Catalogue SQL local sous /tmp ; le chemin REST est prouvé
# sur k3d (docs/handoff/catalogue-moteurs.md).
HELPER="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)/backend/app/src/main/resources/templates/graal_catalog.py"
[ -f "$HELPER" ] || die "module graal introuvable : $HELPER"
PYDIR=$(mktemp -d); trap 'rm -rf "$PYDIR"; [ -n "$cid" ] && docker rm -f "$cid" >/dev/null 2>&1 || true' EXIT
mkdir -p "$PYDIR/graal" && cp "$HELPER" "$PYDIR/graal/__init__.py" && chmod -R a+rX "$PYDIR"
CAT_PY=$(cat <<'EOF'
import json, os
import pandas as pd
import pyiceberg, pyiceberg.io.fsspec as fsspec_io
import ray
assert pyiceberg.__version__ == "0.12.0", pyiceberg.__version__
assert "_graal_lier_signataire" in open(fsspec_io.__file__).read(), "correctif de signature absent"
os.makedirs("/tmp/iceberg/wh", exist_ok=True)
json.dump({"catalog": "graal", "namespace": "t_smoke", "properties": {
    "type": "sql", "uri": "sqlite:////tmp/iceberg/catalog.db", "warehouse": "file:///tmp/iceberg/wh"}},
    open("/tmp/iceberg/iceberg.json", "w"))
os.environ["GRAAL_CATALOG_CONFIG"] = "/tmp/iceberg/iceberg.json"
import graal
graal.catalog().create_namespace("t_smoke")
graal.write_table(pd.DataFrame({"v": range(100)}), "mesures")
ray.init(num_cpus=2, include_dashboard=False, _temp_dir="/tmp/ray")

@ray.remote
def somme(nom):
    import graal  # le worker Ray : même PYTHONPATH, même configuration
    return int(graal.read_table(nom)["v"].sum())

total = ray.get(somme.remote("mesures"))
assert total == sum(range(100)) == int(graal.read_table("mesures")["v"].sum()), total
print(f"pyiceberg {pyiceberg.__version__} (signature corrigée) : table relue par le driver et par une tâche Ray, somme {total}")
ray.shutdown()
EOF
)

step "catalogue graal par le nom : module graal, lu par le driver et par une tâche Ray, racine en lecture seule"
"${RO[@]}" -v "$PYDIR:/opt/graal-test:ro" -e PYTHONPATH=/opt/graal-test -e GRAAL_CATALOG_CONFIG=/tmp/iceberg/iceberg.json "$IMG" \
  sh -c 'cat > /tmp/cat.py && exec python3 /tmp/cat.py' <<<"$CAT_PY" || die "catalogue graal"
ok "table relue par une tâche Ray"

printf '\nSMOKE ray OK (%s)\n' "$IMG"
