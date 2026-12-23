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
<#-- Distributed TensorFlow WITHOUT TFJob (ADR 0018, ADR 0048; record run-orchestrator.md §3.10): N indexed
     pods, all workers, index 0 is the chief of MultiWorkerMirroredStrategy. TF_CONFIG is
     built HERE from the DNS names of the run and the pod index. Module and parameters: user
     values, one inert shell word each (`shq`). -->
#!/bin/bash
<#include "debug.sh.ftl">
<#include "local.prelude.sh.ftl">
<#include "distributed.prelude.sh.ftl">
TF_CONFIG="$(python3 - <<'GRAAL_TF_CONFIG'
import json, os
port = os.environ["GRAAL_PORT"]
workers = [f"{peer}:{port}" for peer in os.environ["GRAAL_PEERS"].split(",")]
print(json.dumps({"cluster": {"worker": workers}, "task": {"type": "worker", "index": int(os.environ["GRAAL_INDEX"])}}))
GRAAL_TF_CONFIG
)"
export TF_CONFIG
graal_wait_dns $(echo "$GRAAL_PEERS" | tr ',' ' ') || exit 3
echo "tensorflow: worker $GRAAL_INDEX of $GRAAL_PODS (TF_CONFIG set)"
python3 -m ${shq(job.options.module)}<#list (job.parameters![]) + (run.parameters![]) as parameter> ${shq(parameter)}</#list>
EXIT_CODE=$?
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
