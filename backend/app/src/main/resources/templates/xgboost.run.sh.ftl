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
<#-- Distributed XGBoost WITHOUT XGBoostJob (ADR 0018, ADR 0048; record §3.13): N + 1 pods; index 0 starts
     the Rabit tracker (ranks sorted by DMLC_TASK_ID = pod index) in the background, then the module at
     rank 0. The user code opens
     `xgboost.collective.CommunicatorContext(dmlc_tracker_uri=…, dmlc_tracker_port=…, dmlc_task_id=…)`
     from DMLC_TRACKER_URI, DMLC_TRACKER_PORT and DMLC_TASK_ID. -->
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
print(f"Rabit tracker: {os.environ['GRAAL_PODS']} worker(s) expected on {os.environ['POD_IP']}:{os.environ['GRAAL_PORT']}", flush=True)
tracker.wait_for()
print("Rabit tracker: finished", flush=True)
GRAAL_XGB_TRACKER
  TRACKER_PID=$!
fi
graal_wait_dns "$GRAAL_COORDINATOR" || exit 3
graal_wait_tcp "$GRAAL_COORDINATOR" "$GRAAL_PORT" || exit 3
echo "xgboost: rank $GRAAL_INDEX of $GRAAL_PODS"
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
