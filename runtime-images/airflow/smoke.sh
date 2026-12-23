#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh: airflow image, under a simulated PSA restricted constraint
# (--cap-drop=ALL --security-opt=no-new-privileges) and WITHOUT --user: it is the
# default identity of the image that is checked (uid/gid 10001).
# Usage: runtime-images/airflow/smoke.sh [image]     (default: graal-rt-test/airflow:3.3.2)
set -euo pipefail
IMG=${1:-graal-rt-test/airflow:3.3.2}

PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RUN=(docker run --rm -i "${PSA[@]}")
RO=("${RUN[@]}" --read-only
    --tmpfs /tmp:rw,exec,nosuid,size=512m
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

step "airflow version, suppliers common-sql / trino / amazon"
"${RUN[@]}" "$IMG" sh -c 'airflow version && python3 -c "
import airflow.providers.common.sql, airflow.providers.trino, airflow.providers.amazon
from airflow.providers.trino.hooks.trino import TrinoHook
from airflow.providers.amazon.aws.hooks.s3 import S3Hook
from airflow.providers.common.sql.operators.sql import SQLExecuteQueryOperator
from importlib.metadata import version as v
print({p: v(p) for p in (\"apache-airflow-providers-common-sql\", \"apache-airflow-providers-trino\", \"apache-airflow-providers-amazon\")})"' \
  || die "airflow / suppliers"
ok "airflow + 3 providers imported"

# Scenario of record §3.16, in a single container: example DAG in
# /workspace/files/dags (folder of the image), SQLite database in /tmp/airflow, connection
# passed through the environment (AIRFLOW_CONN_<ID>, as the unseal will do).
DAGS_SH=$(cat <<'EOF'
set -eu
mkdir -p /workspace/files/dags
cat > /workspace/files/dags/graal_smoke.py <<'PY'
from datetime import datetime
from airflow.sdk import DAG, task
from airflow.providers.standard.operators.bash import BashOperator

with DAG("graal_smoke", start_date=datetime(2026, 1, 1), schedule=None, catchup=False):
    @task
    def compute():
        return sum(i * i for i in range(10))

    @task
    def check(v):
        from airflow.providers.trino.hooks.trino import TrinoHook
        c = TrinoHook.get_connection("graal_trino")          # read from AIRFLOW_CONN_GRAAL_TRINO
        assert c.host == "trino.graal.svc.cluster.local", c.host
        assert v == 285, v
        print("GRAAL-SMOKE check ok", v, c.host)

    BashOperator(task_id="bash", bash_command="echo GRAAL-SMOKE bash ok") >> check(compute())

with DAG("graal_smoke_fail", start_date=datetime(2026, 1, 1), schedule=None, catchup=False):
    @task
    def boom():
        raise RuntimeError("intended failure")
    boom()
PY
# The script of the record (§3.16), as it will be put into r-<key>-run. On Airflow 3.3,
# DagBag lives in airflow.dag_processing.dagbag (airflow.models.dagbag only has
# DBDagBag now) and no longer accepts include_examples (that is AIRFLOW__CORE__LOAD_EXAMPLES).
cat > /tmp/airflow_test.py <<'PY'
import sys
from airflow.dag_processing.dagbag import DagBag
bag = DagBag("/workspace/files/dags")
if bag.import_errors:
    print(bag.import_errors, file=sys.stderr); sys.exit(1)
dr = bag.get_dag(sys.argv[1]).test()
print("GRAAL-SMOKE dag.test()", sys.argv[1], "->", dr.state, "(DagBag from", DagBag.__module__ + ")")
sys.exit(0 if dr.state == "success" else 1)
PY
export AIRFLOW_CONN_GRAAL_TRINO='trino://graal@trino.graal.svc.cluster.local:8443/iceberg?protocol=https'

# Without a prior `airflow db migrate`: does the record assume a ready database?
rc=0; python3 /tmp/airflow_test.py graal_smoke >/tmp/nomigrate.log 2>&1 || rc=$?
echo "INFO dag.test() on a blank database, without db migrate: code $rc ($(grep -m1 -oE 'GRAAL-SMOKE dag.test.*|[A-Za-z.]*(Error|Exception): .{0,120}' /tmp/nomigrate.log | tail -1))"
rm -rf /tmp/airflow; mkdir -p /tmp/airflow

t0=$(date +%s); airflow db migrate >/tmp/migrate.log 2>&1 || { tail -30 /tmp/migrate.log; exit 1; }
echo "airflow db migrate (SQLite /tmp/airflow) : $(( $(date +%s) - t0 )) s"

airflow dags test graal_smoke >/tmp/dags-test.log 2>&1 || { tail -40 /tmp/dags-test.log; exit 1; }
grep -q "GRAAL-SMOKE check ok 285" /tmp/dags-test.log || { tail -40 /tmp/dags-test.log; exit 1; }
grep -q "GRAAL-SMOKE bash ok" /tmp/dags-test.log || { tail -40 /tmp/dags-test.log; exit 1; }
echo "airflow dags test graal_smoke: code 0, task logs on the console"

python3 /tmp/airflow_test.py graal_smoke >/tmp/record-ok.log 2>&1 || { tail -40 /tmp/record-ok.log; exit 1; }
grep -m1 "GRAAL-SMOKE dag.test()" /tmp/record-ok.log
rc=0; python3 /tmp/airflow_test.py graal_smoke_fail >/tmp/record-ko.log 2>&1 || rc=$?
grep -m1 "GRAAL-SMOKE dag.test()" /tmp/record-ko.log || true
[ "$rc" = 1 ] || { echo "Failed DAG: code $rc, expected 1"; tail -40 /tmp/record-ko.log; exit 1; }
echo "record script: DAG succeeded -> 0, DAG failed -> 1"
EOF
)

step "example DAG: db migrate (SQLite), airflow dags test, dag.test() script of the record"
"${RUN[@]}" "$IMG" sh -s <<<"$DAGS_SH" || die "DAG execution"
ok "dags test + dag.test() (success 0, failure 1)"

step "read-only root (only /tmp and /workspace writable)"
"${RO[@]}" "$IMG" sh -s <<<"$DAGS_SH" || die "DAG execution read-only"
ok "same scenario read-only"

printf '\nSMOKE airflow OK (%s)\n' "$IMG"
