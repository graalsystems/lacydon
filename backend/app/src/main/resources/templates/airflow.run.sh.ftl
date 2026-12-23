<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Airflow: ONE DAG executed in the pod (record run-orchestrator.md §3.16, lot L05). No web server,
     no scheduler, no distributed executor: `dag.test()` executes the tasks in the process and
     writes their logs to the console. The DAG files are the job's libraries, placed
     in /workspace by the init container. SQLite database in /tmp (read-only rootfs).
     Connections arrive through the job's environment (AIRFLOW_CONN_<ID>). The exit code is 0 if
     the final state of the DAG run is `success`, 1 otherwise; the state of each task is published in the
     run's results (GRAAL_RUN_RESULTS). The DAG identifier and the parameters are user
     values: passed as arguments, never pasted into the Python. -->
#!/bin/bash
<#include "debug.sh.ftl">
export HOME=/tmp/airflow-home
export AIRFLOW_HOME=/tmp/airflow
export AIRFLOW__CORE__LOAD_EXAMPLES=False
export AIRFLOW__CORE__DAGS_FOLDER=/workspace
mkdir -p "$HOME" "$AIRFLOW_HOME"
cd /workspace
echo "Using /workspace, containing:"
ls /workspace
echo "airflow: SQLite metadata database ($AIRFLOW_HOME)"
airflow db migrate > /tmp/airflow-migrate.log 2>&1 || { tail -40 /tmp/airflow-migrate.log; exit 1; }
cat > /tmp/graal_airflow_test.py <<'GRAAL_AIRFLOW_TEST'
import json
import sys

from airflow.dag_processing.dagbag import DagBag

dag_id, parameters = sys.argv[1], sys.argv[2:]
bag = DagBag("/workspace")
if bag.import_errors:
    for path, error in bag.import_errors.items():
        print(f"airflow: import failed {path}: {error}", file=sys.stderr, flush=True)
dag = bag.get_dag(dag_id)
if dag is None:
    print(f"airflow : DAG notfound : {dag_id} (DAG lus : {sorted(bag.dag_ids)})", file=sys.stderr, flush=True)
    sys.exit(2)
run = dag.test(run_conf={"parameters": parameters})
tasks = {ti.task_id: str(ti.state) for ti in run.get_task_instances()}
print(f"airflow : {dag_id} -> {run.state}", flush=True)
print("GRAAL_RUN_RESULTS " + json.dumps({"dag_id": dag_id, "state": str(run.state), "tasks": tasks}), flush=True)
sys.exit(0 if str(run.state) == "success" else 1)
GRAAL_AIRFLOW_TEST
python3 /tmp/graal_airflow_test.py ${shq(job.options.dagId!"")}<#list (job.parameters![]) + (run.parameters![]) as parameter> ${shq(parameter)}</#list>
EXIT_CODE=$?
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
