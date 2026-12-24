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
<#-- Distributed PyTorch WITHOUT PyTorchJob (ADR 0018, ADR 0048; record §3.11): torchrun with a static
     rendezvous, one node per pod (N + 1: the master at index 0, rank 0), gloo backend on CPU. The master
     is reached by its DNS name of the run; each pod waits for it to resolve. -->
#!/bin/bash
<#include "debug.sh.ftl">
<#include "local.prelude.sh.ftl">
<#include "distributed.prelude.sh.ftl">
graal_wait_dns "$GRAAL_COORDINATOR" || exit 3
echo "pytorch: node $GRAAL_INDEX of $GRAAL_PODS, master $GRAAL_COORDINATOR:$GRAAL_PORT"
torchrun --nnodes="$GRAAL_PODS" --nproc-per-node=${distributed.nproc?c} --node-rank="$GRAAL_INDEX" \
  --master-addr="$GRAAL_COORDINATOR" --master-port="$GRAAL_PORT" --max-restarts=0 \
  -m ${shq(job.options.module)}<#list (job.parameters![]) + (run.parameters![]) as parameter> ${shq(parameter)}</#list>
EXIT_CODE=$?
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
