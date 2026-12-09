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
<#-- MXNet distribué SANS MXJob (ADR 0018, ADR 0048 ; fiche §3.12, D-O5) : rendez-vous ps-lite sur N + 2
     pods — index 0 le scheduler (lié à l'IP du pod : ps-lite refuse un nom, mesuré par le smoke de
     l'image), index 1 le serveur, les N suivants les workers qui exécutent le module. Le scheduler et le
     serveur sortent seuls en 0 quand les workers ont fini. -->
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
  echo "mxnet : scheduler ps-lite sur $POD_IP:$GRAAL_PORT ($DMLC_NUM_WORKER worker(s), 1 serveur)"
  python3 -c 'import mxnet'
else
  graal_wait_dns "$GRAAL_COORDINATOR" || exit 3
  graal_wait_tcp "$GRAAL_COORDINATOR" "$GRAAL_PORT" || exit 3
  DMLC_PS_ROOT_URI="$(graal_resolve "$GRAAL_COORDINATOR")"
  export DMLC_PS_ROOT_URI
  if [ "$GRAAL_INDEX" = "1" ]; then
    export DMLC_ROLE=server
    echo "mxnet : serveur ps-lite, scheduler $DMLC_PS_ROOT_URI:$GRAAL_PORT"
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
