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
<#-- Dask LOCAL (D1, v1.1 ; fiche orchestrateur-runs.md §3.7, LocalRuntimeMode) : un LocalCluster DANS
     le pod — 1 worker, `cpus` threads, limite mémoire = 90 % du conteneur. Plus de KubeCluster
     (dask_kubernetes créait des pods de workers avec un ServiceAccount et un jeton : règle 8), plus de
     ConfigMap kubernetes.yaml. `Client()` du code utilisateur rejoint ce cluster : DASK_SCHEDULER_ADDRESS
     est posé avant de l'appeler (comme en mode distribué).
     Valeurs utilisateur (paquet, module, fonction, fichier, paramètres) en VARIABLES, entre apostrophes
     (`shq`) : jamais collées dans le source Python. -->
<#assign lr = localRuntime>
#!/bin/bash
<#include "debug.sh.ftl">
<#include "local.prelude.sh.ftl">
mkdir -p /tmp/dask
export DASK_TEMPORARY_DIRECTORY=/tmp/dask
export GRAAL_CPUS=${lr.cpus?c}
export GRAAL_DASK_MEMORY_LIMIT=${lr.daskMemoryMb?c}MiB
export GRAAL_DASK_PACKAGE=${shq(job.options.packageName!"")}
export GRAAL_DASK_MODULE=${shq(job.options.moduleName!"")}
export GRAAL_DASK_FUNCTION=${shq(job.options.functionName!"")}
export GRAAL_FILE=${shq(job.options.file!"")}
cat > /tmp/graal_dask_run.py <<'GRAAL_DASK_RUN'
<#include "dask.local.py.ftl">
GRAAL_DASK_RUN
echo "Dask local (LocalCluster, 1 worker, ${lr.cpus?c} thread(s), ${lr.daskMemoryMb?c} MiB)..."
python3 /tmp/graal_dask_run.py<#list (job.parameters![]) + (run.parameters![]) as parameter> ${shq(parameter)}</#list>
EXIT_CODE=$?
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
