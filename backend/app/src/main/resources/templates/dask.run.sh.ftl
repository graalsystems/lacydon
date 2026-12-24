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
<#-- LOCAL Dask (D1, v1.1; record run-orchestrator.md §3.7, LocalRuntimeMode): a LocalCluster INSIDE
     the pod — 1 worker, `cpus` threads, memory limit = 90% of the container. No more KubeCluster
     (dask_kubernetes created worker pods with a ServiceAccount and a token: rule 8), no more
     kubernetes.yaml ConfigMap. The user code's `Client()` joins this cluster: DASK_SCHEDULER_ADDRESS
     is set before calling it (as in distributed mode).
     User values (package, module, function, file, parameters) in VARIABLES, between apostrophes
     (`shq`): never pasted into the Python source. -->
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
