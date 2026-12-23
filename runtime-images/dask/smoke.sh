#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh: dask image, under a simulated PSA restricted constraint
# (--cap-drop=ALL --security-opt=no-new-privileges) and WITHOUT --user: it is the default identity
# of the image that is checked (uid/gid 10001).
# Usage: runtime-images/dask/smoke.sh [image]     (default: graal-rt-test/dask:2026.8.0)
set -euo pipefail
IMG=${1:-graal-rt-test/dask:2026.8.0}

PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RUN=(docker run --rm -i "${PSA[@]}")
# Read-only root: only /tmp and /workspace writable (the emptyDirs of §2.6).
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

# Distributed computation LOCALLY (record §3.7, local mode): LocalCluster with 2 worker processes.
# The script is written to a file: the workers (multiprocessing "spawn") must be able
# to reimport __main__, which a script read from stdin does not allow (the real run
# goes through `python3 -m graal_dask_run`).
LOCAL_PY=$(cat <<'EOF'
import dask, distributed, pandas as pd, pyarrow, s3fs, bokeh
import sklearn, xgboost, lightgbm, joblib  # ML on Dask (2026-11-04)
import dask.array as da, dask.dataframe as dd
from dask.distributed import LocalCluster, Client
if __name__ == "__main__":
    with LocalCluster(n_workers=2, threads_per_worker=1, memory_limit="512MiB",
                      dashboard_address=None) as cluster, Client(cluster) as c:
        assert len(c.scheduler_info()["workers"]) == 2
        s = int((da.arange(1_000_000, chunks=100_000) * 2).sum().compute())
        assert s == 2 * sum(range(1_000_000)), s
        df = dd.from_pandas(pd.DataFrame({"k": [i % 3 for i in range(3000)], "v": range(3000)}), npartitions=4)
        g = df.groupby("k").v.sum().compute().to_dict()
        assert g == {k: sum(range(k, 3000, 3)) for k in range(3)}, g
        assert c.submit(sum, c.map(lambda i: i * i, range(10))).result() == 285
        print(f"dask {dask.__version__} distributed {distributed.__version__} pandas {pd.__version__} "
              f"pyarrow {pyarrow.__version__} s3fs {s3fs.__version__} bokeh {bokeh.__version__} : "
              f"LocalCluster 2 workers, sum {s}, groupby {g}")
EOF
)

step "mode local : LocalCluster (2 workers), array + dataframe + futures"
"${RUN[@]}" "$IMG" sh -c 'cat > /tmp/local.py && exec python3 /tmp/local.py' <<<"$LOCAL_PY" || die "LocalCluster"
ok "local compute"

# Distributed mode of record §3.7 in a single container: scheduler + 2 workers +
# `Client()` driver that reads DASK_SCHEDULER_ADDRESS; bokeh dashboard over HTTP.
DIST_SH=$(cat <<'EOF'
set -eu
dask scheduler --host 127.0.0.1 --port 8786 --dashboard-address 127.0.0.1:8787 >/tmp/scheduler.log 2>&1 &
for i in 0 1; do
  dask worker tcp://127.0.0.1:8786 --nthreads 1 --memory-limit 512MiB --name "w-$i" >"/tmp/worker-$i.log" 2>&1 &
done
code=000
for i in $(seq 60); do
  code=$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:8787/status || true)
  [ "$code" = 200 ] && break; sleep 1
done
echo "dashboard /status: HTTP $code"
[ "$code" = 200 ] || { cat /tmp/scheduler.log; exit 1; }
DASK_SCHEDULER_ADDRESS=tcp://127.0.0.1:8786 python3 -c '
from dask.distributed import Client
import dask.array as da
c = Client()                      # address read from DASK_SCHEDULER_ADDRESS (record §3.7)
c.wait_for_workers(2, timeout=60)
names = sorted(w["name"] for w in c.scheduler_info()["workers"].values())
s = int(da.ones((2000, 2000), chunks=500).sum().compute())
assert s == 4_000_000, s
print("Client() ->", c.scheduler.address, "workers", names, "sum", s)
c.close()'
EOF
)

step "distributed mode: dask scheduler + 2 × dask worker + Client(), HTTP dashboard"
"${RUN[@]}" "$IMG" sh -s <<<"$DIST_SH" || die "distributed mode"
ok "scheduler/workers/driver + HTTP 200"

step "read-only root (only /tmp and /workspace writable)"
"${RO[@]}" "$IMG" sh -c 'cat > /tmp/local.py && exec python3 /tmp/local.py' <<<"$LOCAL_PY" || die "read-only LocalCluster"
ok "read-only LocalCluster"

# `graal` Iceberg catalog by NAME (lot 0, 2026-10-19): the `graal` module as the run writes it
# (backend/app/src/main/resources/templates/graal_catalog.py, mounted read only), pyiceberg and its
# signature fix, then read_table_dask: 3 files = 3 partitions, READ BY 2 WORKERS ("spawn"
# processes, which import `graal` through PYTHONPATH as in the pod). Local SQL catalog under /tmp: the
# REST path (run token, delegated signing) is proven on k3d (docs/handoff/catalogue-moteurs.md).
HELPER="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)/backend/app/src/main/resources/templates/graal_catalog.py"
[ -f "$HELPER" ] || die "graal module not found : $HELPER"
PYDIR=$(mktemp -d); trap 'rm -rf "$PYDIR"; [ -n "$cid" ] && docker rm -f "$cid" >/dev/null 2>&1 || true' EXIT
mkdir -p "$PYDIR/graal" && cp "$HELPER" "$PYDIR/graal/__init__.py" && chmod -R a+rX "$PYDIR"
CAT_PY=$(cat <<'EOF'
import json, os
import pandas as pd
import pyiceberg, pyiceberg.io.fsspec as fsspec_io
from dask.distributed import Client, LocalCluster
if __name__ == "__main__":
    assert pyiceberg.__version__ == "0.12.0", pyiceberg.__version__
    assert "_graal_bind_signer" in open(fsspec_io.__file__).read(), "signature fix missing"
    os.makedirs("/tmp/iceberg/wh", exist_ok=True)
    json.dump({"catalog": "graal", "namespace": "t_smoke", "properties": {
        "type": "sql", "uri": "sqlite:////tmp/iceberg/catalog.db", "warehouse": "file:///tmp/iceberg/wh"}},
        open("/tmp/iceberg/iceberg.json", "w"))
    os.environ["GRAAL_CATALOG_CONFIG"] = "/tmp/iceberg/iceberg.json"
    import graal
    graal.catalog().create_namespace("t_smoke")
    for lot in range(3):
        graal.write_table(pd.DataFrame({"k": [i % 3 for i in range(1000)], "v": range(lot * 1000, lot * 1000 + 1000)}), "measurements")
    assert len(graal.read_table("measurements")) == 3000
    with LocalCluster(n_workers=2, threads_per_worker=1, processes=True, memory_limit="512MiB",
                      dashboard_address=None) as cluster, Client(cluster):
        ddf = graal.read_table_dask("t_smoke.measurements")
        total = int(ddf["v"].sum().compute())
        assert ddf.npartitions == 3 and total == sum(range(3000)), (ddf.npartitions, total)
        by_k = ddf.groupby("k")["v"].count().compute().to_dict()
        assert by_k == {k: 3 * len(range(k, 1000, 3)) for k in range(3)}, by_k
    print(f"pyiceberg {pyiceberg.__version__} (signature fixed): graal.read_table_dask -> "
          f"{ddf.npartitions} partitions, sum {total}, counts {by_k}")
EOF
)

step "graal catalog by name: graal module + read_table_dask (2 workers), read-only root"
"${RO[@]}" -v "$PYDIR:/opt/graal-test:ro" -e PYTHONPATH=/opt/graal-test "$IMG" \
  sh -c 'cat > /tmp/cat.py && exec python3 /tmp/cat.py' <<<"$CAT_PY" || die "catalogue graal"
ok "read_table_dask read by the workers"

printf '\nSMOKE dask OK (%s)\n' "$IMG"
