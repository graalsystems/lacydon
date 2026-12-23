<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%

 #448 (2026-10-29): the parallelism of a run container comes from ITS instance type, not from the node.
 os.cpu_count() returns the node's cores (72 measured on dev for a G1 with 2 vCPUs); pyiceberg (one thread per
 decoded file), pyarrow, polars, BLAS derived their parallelism from it, and memory along with it. The usual
 variables of these libraries are therefore set from the instance type's `cpus`, rounded up (≥ 1);
 PYTHON_CPU_COUNT fixes os.cpu_count() itself (Python ≥ 3.13, ignored before).

 Set BEFORE the user's variables: theirs wins (the last occurrence takes precedence).

 Usage: <#import "_cpu-env.ftl" as cpuenv> then, under `env:`, <@cpuenv.env pad="            " cpus=…/>
-->
<#macro env pad cpus>
<#local n = cpus?ceiling>
<#if n < 1><#local n = 1></#if>
<#list ["GRAAL_CPUS", "PYTHON_CPU_COUNT", "OMP_NUM_THREADS", "OPENBLAS_NUM_THREADS", "MKL_NUM_THREADS", "POLARS_MAX_THREADS", "PYICEBERG_MAX_WORKERS"] as key>
${pad}- name: "${key}"
${pad}  value: "${n?c}"
</#list>
</#macro>
