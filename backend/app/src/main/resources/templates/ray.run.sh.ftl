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
<#-- Ray LOCAL (D1, v1.1 ; fiche orchestrateur-runs.md §3.8, LocalRuntimeMode) : une tête Ray DANS le
     pod (`ray start --head` sur 127.0.0.1, `cpus` CPU, magasin d'objets sur /dev/shm, volume mémoire
     posé par job.yaml), puis le programme de l'utilisateur, dont `ray.init()` rejoint cette tête par
     RAY_ADDRESS. Plus d'adresse de cluster codée en dur (example-cluster-ray-head.ray.svc) ni de
     `ray job submit`, qui ne relayait pas le code de sortie du programme (runtime-images/README.md,
     §3.8) : ici c'est celui de `python3`.
     Ray RÉPARTI (number_workers >= 2 ; DistributedTraining, ADR 0048) : un Job indexé de N + 1 pods. L'index 0
     est la TÊTE (`ray start --head`, 0 CPU : les tâches vont aux workers, la tête ne porte que le GCS et le
     programme de l'utilisateur) ; les autres pods rejoignent par le nom DNS stable de la tête (Service
     headless, distributed.prelude.sh.ftl) puis attendent qu'elle s'arrête. Le code de sortie du run est
     celui de `python3` sur la tête ; un worker qui échoue fait échouer le Job (backoffLimit 0).
     Valeurs utilisateur (module, fichier, paramètres) entre apostrophes (`shq`). -->
<#-- Le module lancé : module_name, préfixé par package_name s'il ne le porte pas déjà (même règle que dask). -->
<#assign rayModule = (job.options.moduleName)!"">
<#assign rayPackage = (job.options.packageName)!"">
<#if rayModule?has_content && rayPackage?has_content && !rayModule?starts_with(rayPackage + ".")><#assign rayModule = rayPackage + "." + rayModule></#if>
#!/bin/bash
<#include "debug.sh.ftl">
<#include "local.prelude.sh.ftl">
export RAY_USAGE_STATS_ENABLED=0
mkdir -p /tmp/ray
<#if distributed??>
<#include "distributed.prelude.sh.ftl">
<#-- /dev/shm = distributed.shmMb : le magasin d'objets en prend les trois quarts (75 Mio au moins, plancher de Ray). -->
<#assign rayStoreMb = [75, (distributed.shmMb * 3 / 4)?floor]?max>
RAY_STORE_BYTES=${(rayStoreMb * 1048576)?c}
graal_wait_dns "$GRAAL_COORDINATOR" || exit 3
HEAD_IP="$(graal_resolve "$GRAAL_COORDINATOR")"
if [ "$GRAAL_INDEX" != "0" ]; then
  echo "Ray worker $GRAAL_INDEX : rejoint la tete $HEAD_IP:$GRAAL_PORT ($GRAAL_CPUS CPU, magasin d'objets $((RAY_STORE_BYTES / 1048576)) MiB)..."
  graal_wait_tcp "$GRAAL_COORDINATOR" "$GRAAL_PORT" || exit 3
  ray start --address="$HEAD_IP:$GRAAL_PORT" --node-ip-address="$POD_IP" \
    --num-cpus="$GRAAL_CPUS" --object-store-memory="$RAY_STORE_BYTES" \
    --disable-usage-stats --temp-dir=/tmp/ray || exit $?
  # Le worker vit tant que la tete repond ; trois sondes manquees de suite (6 s) : le run est fini.
  MISSED=0
  while [ "$MISSED" -lt 3 ]; do
    sleep 2
    if timeout 3 bash -c "exec 3<>/dev/tcp/$HEAD_IP/$GRAAL_PORT" 2>/dev/null; then MISSED=0; else MISSED=$((MISSED + 1)); fi
  done
  ray stop --force >/dev/null 2>&1 || true
  echo "Ray worker $GRAAL_INDEX : tete arretee, fin"
  exit 0
fi
echo "Ray tete ($GRAAL_WORKERS worker(s) attendu(s), magasin d'objets $((RAY_STORE_BYTES / 1048576)) MiB)..."
ray start --head --node-ip-address="$POD_IP" --port="$GRAAL_PORT" \
  --num-cpus=0 --object-store-memory="$RAY_STORE_BYTES" \
  --include-dashboard=false --disable-usage-stats --temp-dir=/tmp/ray || exit $?
export RAY_ADDRESS="$POD_IP:$GRAAL_PORT"
python3 - <<'GRAAL_RAY_NODES' || { ray stop --force >/dev/null 2>&1; exit 3; }
import os, sys, time
import ray
ray.init(address=os.environ["RAY_ADDRESS"], logging_level="ERROR")
want, deadline = int(os.environ["GRAAL_PODS"]), time.time() + 600
while True:
    alive = [n for n in ray.nodes() if n["Alive"]]
    if len(alive) >= want:
        break
    if time.time() > deadline:
        print(f"ray : {len(alive)} noeud(s) sur {want} apres 600 s", file=sys.stderr, flush=True)
        sys.exit(3)
    time.sleep(2)
print(f"ray : {len(alive)} noeuds vivants ({want} attendus) : " + ", ".join(sorted(n["NodeManagerAddress"] for n in alive)), flush=True)
ray.shutdown()
GRAAL_RAY_NODES
<#else>
<#assign lr = localRuntime>
echo "Ray local (tete dans le pod, ${lr.cpus?c} CPU, magasin d'objets ${lr.rayObjectStoreMb?c} MiB)..."
ray start --head --node-ip-address=127.0.0.1 --port=6379 \
  --num-cpus=${lr.cpus?c} --object-store-memory=${(lr.rayObjectStoreMb * 1048576)?c} \
  --include-dashboard=false --disable-usage-stats --temp-dir=/tmp/ray || exit $?
export RAY_ADDRESS=127.0.0.1:6379
</#if>
<#if rayModule?has_content>
python3 -m ${shq(rayModule)}<#list (job.parameters![]) + (run.parameters![]) as parameter> ${shq(parameter)}</#list>
<#elseif job.options.file?has_content>
python3 /workspace/${shq(job.options.file)}<#list (job.parameters![]) + (run.parameters![]) as parameter> ${shq(parameter)}</#list>
<#else>
echo "ray : ni module_name ni file" >&2
false
</#if>
EXIT_CODE=$?
ray stop --force >/dev/null 2>&1 || true
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
