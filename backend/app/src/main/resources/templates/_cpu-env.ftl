<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%

 #448 (2026-10-29) : le parallélisme d'un conteneur de run vient de SON type d'instance, pas du nœud.
 os.cpu_count() rend les cœurs du nœud (72 mesurés sur dev pour un G1 à 2 vCPU) ; pyiceberg (un fil par
 fichier décodé), pyarrow, polars, BLAS en déduisaient leur parallélisme, et la mémoire avec. Les variables
 usuelles de ces bibliothèques sont donc posées depuis `cpus` du type d'instance, arrondi au-dessus (≥ 1) ;
 PYTHON_CPU_COUNT corrige os.cpu_count() lui-même (Python ≥ 3.13, ignorée avant).

 Posées AVANT les variables de l'utilisateur : la sienne gagne (la dernière occurrence l'emporte).

 Usage : <#import "_cpu-env.ftl" as cpuenv> puis, sous `env:`, <@cpuenv.env pad="            " cpus=…/>
-->
<#macro env pad cpus>
<#local n = cpus?ceiling>
<#if n < 1><#local n = 1></#if>
<#list ["GRAAL_CPUS", "PYTHON_CPU_COUNT", "OMP_NUM_THREADS", "OPENBLAS_NUM_THREADS", "MKL_NUM_THREADS", "POLARS_MAX_THREADS", "PYICEBERG_MAX_WORKERS"] as key>
${pad}- name: "${key}"
${pad}  value: "${n?c}"
</#list>
</#macro>
