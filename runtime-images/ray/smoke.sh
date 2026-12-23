#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — ray image, under a simulated PSA restricted constraint
# (--cap-drop=ALL --security-opt=no-new-privileges) and WITHOUT --user: it is the image’s
# default identity that is verified (uid/gid 10001).
# Usage: runtime-images/ray/smoke.sh [image]     (default: graal-rt-test/ray:2.58.0)
set -euo pipefail
IMG=${1:-graal-rt-test/ray:2.58.0}

PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
# /dev/shm in memory, like the `shm` volume of §2.6 (Ray object store).
RUN=(docker run --rm -i "${PSA[@]}" --shm-size=512m)
RO=("${RUN[@]}" --read-only
    --tmpfs /tmp:rw,exec,nosuid,size=2g
    --tmpfs /workspace:rw,exec,nosuid,uid=10001,gid=10001,mode=0770)
step() { printf '\n== %s\n' "$*"; }
ok()   { printf '   OK  %s\n' "$*"; }
die()  { printf '   FAILED  %s\n' "$*" >&2; exit 1; }
cid=""; trap '[ -n "$cid" ] && docker rm -f "$cid" >/dev/null 2>&1 || true' EXIT

step "default identity (without --user)"
ids=$("${RUN[@]}" "$IMG" sh -c 'echo "$(id -u):$(id -g)"')
[ "$ids" = "10001:10001" ] || die "uid:gid = $ids, expected 10001:10001"
ok "uid:gid = $ids"

step "tini as PID 1, curl present"
"${RUN[@]}" "$IMG" sh -c '[ "$(cat /proc/1/comm)" = tini ] || { echo "PID 1 = $(cat /proc/1/comm)"; exit 1; }
  /usr/bin/tini --version; curl --version | head -1' || die "tini/curl"
ok "PID 1 = tini"

step "template command (§6.4): tini -g -- /bin/sh …, exit code relayed"
rc=0; "${RUN[@]}" --entrypoint /usr/bin/tini "$IMG" -g -- /bin/sh -c 'exit 3' || rc=$?
[ "$rc" = 3 ] || die "code $rc, expected 3"
ok "code 3 relayed"

step "SIGTERM relayed by tini (python without a handler)"
cid=$(docker run -d "${PSA[@]}" "$IMG" python3 -c 'import time; time.sleep(600)')
sleep 2; t0=$(date +%s%N); docker stop -t 10 "$cid" >/dev/null; t1=$(date +%s%N)
rc=$(docker inspect -f '{{.State.ExitCode}}' "$cid"); docker rm "$cid" >/dev/null; cid=""
ms=$(( (t1 - t0) / 1000000 ))
[ "$rc" = 143 ] && [ "$ms" -lt 5000 ] || die "code $rc en ${ms} ms (expected 143, < 5 s)"
ok "stopped in ${ms} ms, code 143"

# LOCAL distributed compute (record §3.8, local mode): ray.init() in the container,
# remote tasks + actor.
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
print(f"ray {ray.__version__}: {int(ray.cluster_resources()['CPU'])} CPUs, sum of squares {s}, actor 45")
ray.shutdown()
EOF
)

step "local mode: ray.init(), 100 tasks + one actor"
"${RUN[@]}" "$IMG" python3 - <<<"$LOCAL_PY" || die "ray local"
ok "local compute"

# Distributed mode of record §3.8 (head + `ray job submit` driver) in one container:
# jobs API and dashboard over HTTP, and driver exit code (§12: "End:
# exit code of ray job submit, to be checked").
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
echo "jobs API /api/version: HTTP $code ($(curl -s http://127.0.0.1:8265/api/version))"
[ "$code" = 200 ] || exit 1
mkdir -p /tmp/job
cat > /tmp/job/main.py <<'PY'
import ray
ray.init()
print("sum", sum(ray.get([ray.remote(lambda x: x * x).remote(i) for i in range(10)])))
PY
out=$(ray job submit --address http://127.0.0.1:8265 --working-dir /tmp/job -- python main.py 2>&1)
echo "$out" | grep -q "sum 285" || { echo "$out"; exit 1; }
echo "ray job submit (success): code 0, output 'sum 285'"
rc=0
ray job submit --address http://127.0.0.1:8265 -- python -c 'import sys; sys.exit(3)' >/tmp/fail.log 2>&1 || rc=$?
echo "ray job submit (job exiting with 3): code $rc"
[ "$rc" != 0 ] || { cat /tmp/fail.log; exit 1; }
ray stop >/dev/null 2>&1
EOF
)

step "distributed mode: ray start --head + ray job submit, HTTP API, exit codes"
"${RUN[@]}" "$IMG" sh -s <<<"$DIST_SH" || die "head + job submit"
ok "head, HTTP API 200, success 0 / failure ≠ 0"

step "read-only root (only /tmp and /workspace writable)"
"${RO[@]}" "$IMG" python3 - <<<"$LOCAL_PY" || die "read-only local ray"
ok "read-only local ray"

# `graal` Iceberg catalog by NAME (lot 0, 2026-10-19): the `graal` module as the run writes it
# (backend/app/src/main/resources/templates/graal_catalog.py, mounted read-only), pyiceberg and its
# fix, a table written then read back by graal.read_table and by a Ray task (the worker imports
# `graal` through PYTHONPATH, as in the pod). Local SQL catalog under /tmp; the REST path is proven
# on k3d (docs/handoff/catalogue-moteurs.md).
HELPER="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)/backend/app/src/main/resources/templates/graal_catalog.py"
[ -f "$HELPER" ] || die "graal module not found : $HELPER"
PYDIR=$(mktemp -d); trap 'rm -rf "$PYDIR"; [ -n "$cid" ] && docker rm -f "$cid" >/dev/null 2>&1 || true' EXIT
mkdir -p "$PYDIR/graal" && cp "$HELPER" "$PYDIR/graal/__init__.py" && chmod -R a+rX "$PYDIR"
CAT_PY=$(cat <<'EOF'
import json, os
import pandas as pd
import pyiceberg, pyiceberg.io.fsspec as fsspec_io
import ray
assert pyiceberg.__version__ == "0.12.0", pyiceberg.__version__
assert "_graal_bind_signer" in open(fsspec_io.__file__).read(), "signature fix missing"
os.makedirs("/tmp/iceberg/wh", exist_ok=True)
json.dump({"catalog": "graal", "namespace": "t_smoke", "properties": {
    "type": "sql", "uri": "sqlite:////tmp/iceberg/catalog.db", "warehouse": "file:///tmp/iceberg/wh"}},
    open("/tmp/iceberg/iceberg.json", "w"))
os.environ["GRAAL_CATALOG_CONFIG"] = "/tmp/iceberg/iceberg.json"
import graal
graal.catalog().create_namespace("t_smoke")
graal.write_table(pd.DataFrame({"v": range(100)}), "measurements")
ray.init(num_cpus=2, include_dashboard=False, _temp_dir="/tmp/ray")

@ray.remote
def amount_sum(item_name):
    import graal  # the Ray worker: same PYTHONPATH, same configuration
    return int(graal.read_table(item_name)["v"].sum())

total = ray.get(amount_sum.remote("measurements"))
assert total == sum(range(100)) == int(graal.read_table("measurements")["v"].sum()), total
print(f"pyiceberg {pyiceberg.__version__} (signing fixed): table read back by the driver and by a Ray task, sum {total}")
ray.shutdown()
EOF
)

step "graal catalog by name: graal module, read by the driver and by a Ray task, read-only root"
"${RO[@]}" -v "$PYDIR:/opt/graal-test:ro" -e PYTHONPATH=/opt/graal-test -e GRAAL_CATALOG_CONFIG=/tmp/iceberg/iceberg.json "$IMG" \
  sh -c 'cat > /tmp/cat.py && exec python3 /tmp/cat.py' <<<"$CAT_PY" || die "catalogue graal"
ok "table read back by a Ray task"

printf '\nSMOKE ray OK (%s)\n' "$IMG"
