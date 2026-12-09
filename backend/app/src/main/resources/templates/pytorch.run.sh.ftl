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
<#-- PyTorch distribué SANS PyTorchJob (ADR 0018, ADR 0048 ; fiche §3.11) : torchrun en rendez-vous
     statique, un nœud par pod (N + 1 : le maître à l'index 0, rang 0), backend gloo sur CPU. Le maître
     est joint par son nom DNS du run ; chaque pod attend qu'il se résolve. -->
#!/bin/bash
<#include "debug.sh.ftl">
<#include "local.prelude.sh.ftl">
<#include "distributed.prelude.sh.ftl">
graal_wait_dns "$GRAAL_COORDINATOR" || exit 3
echo "pytorch : nœud $GRAAL_INDEX sur $GRAAL_PODS, maître $GRAAL_COORDINATOR:$GRAAL_PORT"
torchrun --nnodes="$GRAAL_PODS" --nproc-per-node=${distributed.nproc?c} --node-rank="$GRAAL_INDEX" \
  --master-addr="$GRAAL_COORDINATOR" --master-port="$GRAAL_PORT" --max-restarts=0 \
  -m ${shq(job.options.module)}<#list (job.parameters![]) + (run.parameters![]) as parameter> ${shq(parameter)}</#list>
EXIT_CODE=$?
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
