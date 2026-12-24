#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke jupyter: simulated PSA restricted (--cap-drop=ALL, no-new-privileges, WITHOUT --user: we
# prove the DEFAULT identity of the image), read-only root (--read-only + tmpfs on
# /tmp, /workspace and HOME, like the pod's emptyDirs), then:
#   1. uid 10001, gid 100 (documented exception), tini, curl, versions of the pip additions;
#   2. a real computation: notebook executed by a kernel (jupyter nbconvert --execute): numpy,
#      pandas, scikit-learn, duckdb, and an MLflow run in a local store;
#   3. the server started with the image's ENTRYPOINT and the args of §4.2
#      (--ServerApp.ip=127.0.0.1, base_url /w/smoke/, empty token): PID 1 = tini, /api → 200,
#      a kernel created then deleted through the REST API, listening on 127.0.0.1:8888 only.
# Usage: runtime-images/jupyter/smoke.sh [image]   (default graal-rt-test/jupyter:2026-09-21)
set -euo pipefail

IMG="${1:-graal-rt-test/jupyter:2026-09-21}"
NAME="graal-rt-smoke-jupyter-$$"
BASE=/w/smoke
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,mode=1777
    --tmpfs /workspace:rw,exec,mode=1777
    --tmpfs /home/jovyan:rw,exec,mode=1777)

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

# --entrypoint: docker-stacks' start.sh writes its logs to stdout; here only the identity
# is read. The real ENTRYPOINT (tini + start.sh) is exercised at item 3.
echo "== default identity (without --user)"
uid=$(docker run --rm "${PSA[@]}" --entrypoint id "$IMG" -u)
gid=$(docker run --rm "${PSA[@]}" --entrypoint id "$IMG" -g)
[ "$uid" = 10001 ] || fail "id -u = $uid, expected 10001"
[ "$gid" = 100 ] || fail "id -g = $gid, expected 100 (users, documented exception)"
ep=$(docker image inspect -f '{{json .Config.Entrypoint}}' "$IMG")
[ "$ep" = '["/usr/bin/tini","-g","--","start.sh"]' ] || fail "ENTRYPOINT = $ep"
docker run --rm "${PSA[@]}" --entrypoint sh "$IMG" -c '
  id; curl --version | head -1; test -x /usr/bin/tini && echo "tini: $(/usr/bin/tini --version)"
  python -c "from importlib.metadata import version as v; print(*(f\"{d}={v(d)}\" for d in (\"mlflow\", \"trino\", \"boto3\", \"duckdb\", \"pyiceberg\")))"'

echo "== computation in a kernel (nbconvert --execute), read-only root"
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
amount_sum = duckdb.sql("SELECT sum(v) AS s FROM range(1, 5) t(v)").fetchone()[0]
mlflow.set_tracking_uri("file:///tmp/mlruns")
with mlflow.start_run() as r:
    mlflow.log_metric("pred", pred)
lu = mlflow.tracking.MlflowClient().get_run(r.info.run_id).data.metrics["pred"]
print(f"RESULTAT pred={pred:.1f} duckdb={amount_sum} mlflow={lu:.1f}")
'''
nb = nbformat.v4.new_notebook(cells=[nbformat.v4.new_code_cell(code)])
nbformat.write(nb, "/tmp/smoke.ipynb")
PY
jupyter nbconvert --to notebook --execute /tmp/smoke.ipynb --output /tmp/smoke.out.ipynb >/dev/null 2>&1
python -c 'import nbformat; c = nbformat.read("/tmp/smoke.out.ipynb", as_version=4).cells[0]; print("".join(o.get("text", "") for o in c.outputs))'
EOF
)
echo "$out"
grep -q 'RESULTAT pred=21.0 duckdb=10 mlflow=21.0' <<<"$out" || fail "unexpected kernel computation"

# `graal` Iceberg catalog by NAME in a kernel (lot 0, 2026-10-19; notebook jobs): the `graal`
# module as the run writes it (backend/…/templates/graal_catalog.py, mounted read only), pyiceberg
# and its fix, a table written then read back by graal.read_table and by DuckDB (to_duckdb). Local
# SQL catalog under /tmp; the REST path is proven on k3d (docs/handoff/catalogue-moteurs.md).
echo "== graal catalog by name in a kernel (graal module, fixed pyiceberg, DuckDB)"
HELPER="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)/backend/app/src/main/resources/templates/graal_catalog.py"
[ -f "$HELPER" ] || fail "graal module not found : $HELPER"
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
assert "_graal_bind_signer" in open(fsspec_io.__file__).read(), "signature fix missing"
graal.catalog().create_namespace("t_smoke")
graal.write_table(pd.DataFrame({"v": [1, 2, 3, 4]}), "measurements")
lu = int(graal.read_table("measurements")["v"].sum())
con = graal.load_table("measurements").scan().to_duckdb(table_name="measurements")
duck = con.execute("SELECT sum(v) FROM measurements").fetchone()[0]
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
grep -q 'CATALOGUE pyiceberg=0.12.0 lu=10 duckdb=10' <<<"$out" || fail "graal catalog in the kernel"

echo "== server: image ENTRYPOINT, args of §4.2 (read-only root)"
docker run -d --name "$NAME" "${PSA[@]}" "${RO[@]}" "$IMG" \
  start-notebook.py --ServerApp.ip=127.0.0.1 --ServerApp.base_url=$BASE/ \
  --IdentityProvider.token='' >/dev/null
pid1=$(x cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1, expected tini"
echo "PID 1 = $pid1"

for _ in $(seq 1 60); do
  if x curl -fsS -o /dev/null "http://127.0.0.1:8888$BASE/api" 2>/dev/null; then ready=1; break; fi
  sleep 2
done
[ "${ready:-0}" = 1 ] || fail "server not ready after 120 s"
echo "$BASE/api : $(x curl -s -w ' HTTP %{http_code}' "http://127.0.0.1:8888$BASE/api")"

# Without authentication, jupyter_server requires the XSRF token on POST/DELETE: it is taken
# as the browser does, from the `_xsrf` cookie set by the /lab page.
lab=$(x curl -s -c /tmp/cj -o /dev/null -w '%{http_code}' "http://127.0.0.1:8888$BASE/lab")
[ "$lab" = 200 ] || fail "$BASE/lab : HTTP $lab"
xsrf=$(x awk '$6 == "_xsrf" { print $7 }' /tmp/cj)
[ -n "$xsrf" ] || fail "no _xsrf cookie"
kid=$(x curl -fsS -b /tmp/cj -H "X-XSRFToken: $xsrf" -H 'Content-Type: application/json' \
      -X POST -d '{"name":"python3"}' "http://127.0.0.1:8888$BASE/api/kernels" \
      | sed -n 's/.*"id": *"\([^"]*\)".*/\1/p')
[ -n "$kid" ] || fail "kernel creation refused"
echo "kernel created: $kid"
del=$(x curl -s -b /tmp/cj -H "X-XSRFToken: $xsrf" -o /dev/null -w '%{http_code}' \
      -X DELETE "http://127.0.0.1:8888$BASE/api/kernels/$kid")
[ "$del" = 204 ] || fail "kernel deletion: HTTP $del"

echo "== listening"
L=$(listeners); echo "$L"
grep -Eq '^(127\.0\.0\.1|\[::ffff:127\.0\.0\.1\]):8888$' <<<"$L" || fail "8888 not on 127.0.0.1"
if grep -Eq '^(0\.0\.0\.0|\[::\]):8888$' <<<"$L"; then fail "8888 exposed beyond loopback"; fi

echo "SMOKE jupyter OK: uid 10001 gid 100, tini PID 1, RO root, kernel (2x+1 = 21, duckdb, MLflow, graal catalog), 127.0.0.1:8888, HTTP 200"
