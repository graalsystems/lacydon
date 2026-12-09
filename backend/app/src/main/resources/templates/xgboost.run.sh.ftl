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
<#-- XGBoost distribué SANS XGBoostJob (ADR 0018, ADR 0048 ; fiche §3.13) : N + 1 pods ; l'index 0 lance
     le tracker Rabit (rangs triés par DMLC_TASK_ID = index du pod) en arrière-plan, puis le module au
     rang 0. Le code de l'utilisateur ouvre
     `xgboost.collective.CommunicatorContext(dmlc_tracker_uri=…, dmlc_tracker_port=…, dmlc_task_id=…)`
     depuis DMLC_TRACKER_URI, DMLC_TRACKER_PORT et DMLC_TASK_ID. -->
#!/bin/bash
<#include "debug.sh.ftl">
<#include "local.prelude.sh.ftl">
<#include "distributed.prelude.sh.ftl">
export DMLC_TRACKER_URI="$GRAAL_COORDINATOR"
export DMLC_TRACKER_PORT="$GRAAL_PORT"
export DMLC_NUM_WORKER="$GRAAL_PODS"
export DMLC_TASK_ID="$GRAAL_INDEX"
TRACKER_PID=""
if [ "$GRAAL_INDEX" = "0" ]; then
  python3 - <<'GRAAL_XGB_TRACKER' &
import os
from xgboost.tracker import RabitTracker
tracker = RabitTracker(n_workers=int(os.environ["GRAAL_PODS"]), host_ip=os.environ["POD_IP"],
                       port=int(os.environ["GRAAL_PORT"]), sortby="task")
tracker.start()
print(f"tracker Rabit : {os.environ['GRAAL_PODS']} worker(s) attendu(s) sur {os.environ['POD_IP']}:{os.environ['GRAAL_PORT']}", flush=True)
tracker.wait_for()
print("tracker Rabit : terminé", flush=True)
GRAAL_XGB_TRACKER
  TRACKER_PID=$!
fi
graal_wait_dns "$GRAAL_COORDINATOR" || exit 3
graal_wait_tcp "$GRAAL_COORDINATOR" "$GRAAL_PORT" || exit 3
echo "xgboost : rang $GRAAL_INDEX sur $GRAAL_PODS"
python3 -m ${shq(job.options.module)}<#list (job.parameters![]) + (run.parameters![]) as parameter> ${shq(parameter)}</#list>
EXIT_CODE=$?
if [ -n "$TRACKER_PID" ]; then
  if [ "$EXIT_CODE" = "0" ]; then
    wait "$TRACKER_PID" || EXIT_CODE=$?
  else
    kill "$TRACKER_PID" 2>/dev/null
  fi
fi
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
