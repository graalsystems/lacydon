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
<#-- TensorFlow distribué SANS TFJob (ADR 0018, ADR 0048 ; fiche orchestrateur-runs.md §3.10) : N pods
     indexés, tous workers, l'index 0 est le chef de MultiWorkerMirroredStrategy. TF_CONFIG est
     construit ICI depuis les noms DNS du run et l'index du pod. Module et paramètres : valeurs de
     l'utilisateur, un mot shell inerte chacun (`shq`). -->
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
echo "tensorflow : worker $GRAAL_INDEX sur $GRAAL_PODS (TF_CONFIG posé)"
python3 -m ${shq(job.options.module)}<#list (job.parameters![]) + (run.parameters![]) as parameter> ${shq(parameter)}</#list>
EXIT_CODE=$?
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
