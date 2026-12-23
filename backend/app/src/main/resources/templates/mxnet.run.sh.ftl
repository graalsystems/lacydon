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
<#-- Distributed MXNet WITHOUT MXJob (ADR 0018, ADR 0048; record §3.12, D-O5): ps-lite rendezvous on N + 2
     pods — index 0 the scheduler (bound to the pod IP: ps-lite rejects a name, measured by the image
     smoke test), index 1 the server, the next N the workers that execute the module. The scheduler and the
     server exit with 0 on their own when the workers are done. -->
#!/bin/bash
<#include "debug.sh.ftl">
<#include "local.prelude.sh.ftl">
<#include "distributed.prelude.sh.ftl">
export DMLC_PS_ROOT_PORT="$GRAAL_PORT"
export DMLC_NUM_SERVER=1
export DMLC_NUM_WORKER="$GRAAL_WORKERS"
export DMLC_NODE_HOST="$POD_IP"
if [ "$GRAAL_INDEX" = "0" ]; then
  export DMLC_ROLE=scheduler
  export DMLC_PS_ROOT_URI="$POD_IP"
  echo "mxnet: ps-lite scheduler on $POD_IP:$GRAAL_PORT ($DMLC_NUM_WORKER worker(s), 1 server)"
  python3 -c 'import mxnet'
else
  graal_wait_dns "$GRAAL_COORDINATOR" || exit 3
  graal_wait_tcp "$GRAAL_COORDINATOR" "$GRAAL_PORT" || exit 3
  DMLC_PS_ROOT_URI="$(graal_resolve "$GRAAL_COORDINATOR")"
  export DMLC_PS_ROOT_URI
  if [ "$GRAAL_INDEX" = "1" ]; then
    export DMLC_ROLE=server
    echo "mxnet : server ps-lite, scheduler $DMLC_PS_ROOT_URI:$GRAAL_PORT"
    python3 -c 'import mxnet'
  else
    export DMLC_ROLE=worker
    echo "mxnet : worker $((GRAAL_INDEX - 2)) sur $DMLC_NUM_WORKER, scheduler $DMLC_PS_ROOT_URI:$GRAAL_PORT"
    python3 -m ${shq(job.options.module)}<#list (job.parameters![]) + (run.parameters![]) as parameter> ${shq(parameter)}</#list>
  fi
fi
EXIT_CODE=$?
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
