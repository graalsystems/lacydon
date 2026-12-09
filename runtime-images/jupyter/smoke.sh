#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke jupyter — PSA restricted simulé (--cap-drop=ALL, no-new-privileges, SANS --user : on
# prouve l'identité PAR DÉFAUT de l'image), racine en lecture seule (--read-only + tmpfs sur
# /tmp, /workspace et HOME, comme les emptyDir du pod), puis :
#   1. uid 10001, gid 100 (exception documentée), tini, curl, versions des ajouts pip ;
#   2. un vrai calcul : notebook exécuté par un noyau (jupyter nbconvert --execute) — numpy,
#      pandas, scikit-learn, duckdb, et un run MLflow dans un magasin local ;
#   3. le serveur démarré avec l'ENTRYPOINT de l'image et les args du §4.2
#      (--ServerApp.ip=127.0.0.1, base_url /w/smoke/, jeton vide) : PID 1 = tini, /api → 200,
#      un noyau créé puis supprimé par l'API REST, écoute sur 127.0.0.1:8888 seulement.
# Usage : runtime-images/jupyter/smoke.sh [image]   (défaut graal-rt-test/jupyter:2026-09-21)
set -euo pipefail

IMG="${1:-graal-rt-test/jupyter:2026-09-21}"
NAME="graal-rt-smoke-jupyter-$$"
BASE=/w/smoke
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,mode=1777
    --tmpfs /workspace:rw,exec,mode=1777
    --tmpfs /home/jovyan:rw,exec,mode=1777)

fail() { echo "ÉCHEC: $*" >&2; docker logs --tail 60 "$NAME" >&2 2>/dev/null || true; exit 1; }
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

# --entrypoint : start.sh de docker-stacks écrit ses journaux sur stdout ; on lit ici
# l'identité seule. L'ENTRYPOINT réel (tini + start.sh) est exercé au point 3.
echo "== identité par défaut (sans --user)"
uid=$(docker run --rm "${PSA[@]}" --entrypoint id "$IMG" -u)
gid=$(docker run --rm "${PSA[@]}" --entrypoint id "$IMG" -g)
[ "$uid" = 10001 ] || fail "id -u = $uid, attendu 10001"
[ "$gid" = 100 ] || fail "id -g = $gid, attendu 100 (users, exception documentée)"
ep=$(docker image inspect -f '{{json .Config.Entrypoint}}' "$IMG")
[ "$ep" = '["/usr/bin/tini","-g","--","start.sh"]' ] || fail "ENTRYPOINT = $ep"
docker run --rm "${PSA[@]}" --entrypoint sh "$IMG" -c '
  id; curl --version | head -1; test -x /usr/bin/tini && echo "tini: $(/usr/bin/tini --version)"
  python -c "from importlib.metadata import version as v; print(*(f\"{d}={v(d)}\" for d in (\"mlflow\", \"trino\", \"boto3\", \"duckdb\", \"pyiceberg\")))"'

echo "== calcul dans un noyau (nbconvert --execute), racine en lecture seule"
out=$(docker run --rm -i "${PSA[@]}" "${RO[@]}" -e MLFLOW_ALLOW_FILE_STORE=true \
      --entrypoint bash "$IMG" -euo pipefail -s <<'EOF'
cd /tmp
python - <<'PY'
import nbformat
code = r'''
import duckdb, mlflow, numpy as np, pandas as pd
from sklearn.linear_model import LinearRegression
x = np.arange(4).reshape(-1, 1)
m = LinearRegression().fit(x, 2 * x.ravel() + 1)
pred = float(m.predict([[10]])[0])
somme = duckdb.sql("SELECT sum(v) AS s FROM range(1, 5) t(v)").fetchone()[0]
mlflow.set_tracking_uri("file:///tmp/mlruns")
with mlflow.start_run() as r:
    mlflow.log_metric("pred", pred)
lu = mlflow.tracking.MlflowClient().get_run(r.info.run_id).data.metrics["pred"]
print(f"RESULTAT pred={pred:.1f} duckdb={somme} mlflow={lu:.1f}")
'''
nb = nbformat.v4.new_notebook(cells=[nbformat.v4.new_code_cell(code)])
nbformat.write(nb, "/tmp/smoke.ipynb")
PY
jupyter nbconvert --to notebook --execute /tmp/smoke.ipynb --output /tmp/smoke.out.ipynb >/dev/null 2>&1
python -c 'import nbformat; c = nbformat.read("/tmp/smoke.out.ipynb", as_version=4).cells[0]; print("".join(o.get("text", "") for o in c.outputs))'
EOF
)
echo "$out"
grep -q 'RESULTAT pred=21.0 duckdb=10 mlflow=21.0' <<<"$out" || fail "calcul du noyau inattendu"

# Catalogue Iceberg `graal` par le NOM dans un noyau (lot 0, 2026-10-19 ; jobs notebook) : le module
# `graal` tel que le run l'écrit (backend/…/templates/graal_catalog.py, monté en lecture seule), pyiceberg
# et son correctif, une table écrite puis relue par graal.read_table et par DuckDB (to_duckdb). Catalogue
# SQL local sous /tmp ; le chemin REST est prouvé sur k3d (docs/handoff/catalogue-moteurs.md).
echo "== catalogue graal par le nom dans un noyau (module graal, pyiceberg corrigé, DuckDB)"
HELPER="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)/backend/app/src/main/resources/templates/graal_catalog.py"
[ -f "$HELPER" ] || fail "module graal introuvable : $HELPER"
PYDIR=$(mktemp -d); mkdir -p "$PYDIR/graal" && cp "$HELPER" "$PYDIR/graal/__init__.py" && chmod -R a+rX "$PYDIR"
out=$(docker run --rm -i "${PSA[@]}" "${RO[@]}" -v "$PYDIR:/opt/graal-test:ro" -e PYTHONPATH=/opt/graal-test \
      -e GRAAL_CATALOG_CONFIG=/tmp/iceberg/iceberg.json --entrypoint bash "$IMG" -euo pipefail -s <<'EOF'
cd /tmp
mkdir -p /tmp/iceberg/wh
printf '%s' '{"catalog":"graal","namespace":"t_smoke","properties":{"type":"sql","uri":"sqlite:////tmp/iceberg/catalog.db","warehouse":"file:///tmp/iceberg/wh"}}' > /tmp/iceberg/iceberg.json
python - <<'PY'
import nbformat
code = r"""
import pandas as pd, pyiceberg, pyiceberg.io.fsspec as fsspec_io, graal
assert "_graal_lier_signataire" in open(fsspec_io.__file__).read(), "correctif de signature absent"
graal.catalog().create_namespace("t_smoke")
graal.write_table(pd.DataFrame({"v": [1, 2, 3, 4]}), "mesures")
lu = int(graal.read_table("mesures")["v"].sum())
con = graal.load_table("mesures").scan().to_duckdb(table_name="mesures")
duck = con.execute("SELECT sum(v) FROM mesures").fetchone()[0]
print(f"CATALOGUE pyiceberg={pyiceberg.__version__} lu={lu} duckdb={duck}")
"""
nb = nbformat.v4.new_notebook(cells=[nbformat.v4.new_code_cell(code)])
nbformat.write(nb, "/tmp/cat.ipynb")
PY
jupyter nbconvert --to notebook --execute /tmp/cat.ipynb --output /tmp/cat.out.ipynb >/dev/null 2>&1
python -c 'import nbformat; c = nbformat.read("/tmp/cat.out.ipynb", as_version=4).cells[0]; print("".join(o.get("text", "") for o in c.outputs))'
EOF
)
rm -rf "$PYDIR"
echo "$out"
grep -q 'CATALOGUE pyiceberg=0.12.0 lu=10 duckdb=10' <<<"$out" || fail "catalogue graal dans le noyau"

echo "== serveur : ENTRYPOINT de l'image, args du §4.2 (racine en lecture seule)"
docker run -d --name "$NAME" "${PSA[@]}" "${RO[@]}" "$IMG" \
  start-notebook.py --ServerApp.ip=127.0.0.1 --ServerApp.base_url=$BASE/ \
  --IdentityProvider.token='' >/dev/null
pid1=$(x cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1, attendu tini"
echo "PID 1 = $pid1"

for _ in $(seq 1 60); do
  if x curl -fsS -o /dev/null "http://127.0.0.1:8888$BASE/api" 2>/dev/null; then ready=1; break; fi
  sleep 2
done
[ "${ready:-0}" = 1 ] || fail "serveur non prêt après 120 s"
echo "$BASE/api : $(x curl -s -w ' HTTP %{http_code}' "http://127.0.0.1:8888$BASE/api")"

# Sans authentification, jupyter_server exige le jeton XSRF sur POST/DELETE : on le prend
# comme le navigateur, dans le cookie `_xsrf` posé par la page /lab.
lab=$(x curl -s -c /tmp/cj -o /dev/null -w '%{http_code}' "http://127.0.0.1:8888$BASE/lab")
[ "$lab" = 200 ] || fail "$BASE/lab : HTTP $lab"
xsrf=$(x awk '$6 == "_xsrf" { print $7 }' /tmp/cj)
[ -n "$xsrf" ] || fail "pas de cookie _xsrf"
kid=$(x curl -fsS -b /tmp/cj -H "X-XSRFToken: $xsrf" -H 'Content-Type: application/json' \
      -X POST -d '{"name":"python3"}' "http://127.0.0.1:8888$BASE/api/kernels" \
      | sed -n 's/.*"id": *"\([^"]*\)".*/\1/p')
[ -n "$kid" ] || fail "création de noyau refusée"
echo "noyau créé : $kid"
del=$(x curl -s -b /tmp/cj -H "X-XSRFToken: $xsrf" -o /dev/null -w '%{http_code}' \
      -X DELETE "http://127.0.0.1:8888$BASE/api/kernels/$kid")
[ "$del" = 204 ] || fail "suppression du noyau : HTTP $del"

echo "== écoute"
L=$(listeners); echo "$L"
grep -Eq '^(127\.0\.0\.1|\[::ffff:127\.0\.0\.1\]):8888$' <<<"$L" || fail "8888 pas sur 127.0.0.1"
if grep -Eq '^(0\.0\.0\.0|\[::\]):8888$' <<<"$L"; then fail "8888 exposé hors loopback"; fi

echo "SMOKE jupyter OK : uid 10001 gid 100, tini PID 1, racine RO, noyau (2x+1 = 21, duckdb, MLflow, catalogue graal), 127.0.0.1:8888, HTTP 200"
