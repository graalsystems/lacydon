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
<#-- Airflow : UN DAG exécuté dans le pod (fiche orchestrateur-runs.md §3.16, lot L05). Ni serveur web,
     ni ordonnanceur, ni exécuteur distribué : `dag.test()` exécute les tâches dans le processus et
     écrit leurs journaux sur la console. Les fichiers du DAG sont les bibliothèques du job, posées
     dans /workspace par l'init-container. Base SQLite dans /tmp (rootfs en lecture seule). Les
     connexions arrivent par l'environnement du job (AIRFLOW_CONN_<ID>). Le code de sortie est 0 si
     l'état final du run de DAG est `success`, 1 sinon ; l'état de chaque tâche est publié dans les
     résultats du run (GRAAL_RUN_RESULTS). L'identifiant du DAG et les paramètres sont des valeurs de
     l'utilisateur : passés en arguments, jamais collés dans le Python. -->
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
echo "airflow : base de métadonnées SQLite ($AIRFLOW_HOME)"
airflow db migrate > /tmp/airflow-migrate.log 2>&1 || { tail -40 /tmp/airflow-migrate.log; exit 1; }
cat > /tmp/graal_airflow_test.py <<'GRAAL_AIRFLOW_TEST'
import json
import sys

from airflow.dag_processing.dagbag import DagBag

dag_id, parameters = sys.argv[1], sys.argv[2:]
bag = DagBag("/workspace")
if bag.import_errors:
    for path, error in bag.import_errors.items():
        print(f"airflow : import en échec {path} : {error}", file=sys.stderr, flush=True)
dag = bag.get_dag(dag_id)
if dag is None:
    print(f"airflow : DAG introuvable : {dag_id} (DAG lus : {sorted(bag.dag_ids)})", file=sys.stderr, flush=True)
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
