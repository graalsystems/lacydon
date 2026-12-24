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
<#-- LOCAL Ray (D1, v1.1; record run-orchestrator.md §3.8, LocalRuntimeMode): a Ray head INSIDE the
     pod (`ray start --head` on 127.0.0.1, `cpus` CPUs, object store on /dev/shm, memory volume
     set by job.yaml), then the user's program, whose `ray.init()` joins that head through
     RAY_ADDRESS. No more hard-coded cluster address (example-cluster-ray-head.ray.svc) nor
     `ray job submit`, which did not relay the program's exit code (runtime-images/README.md,
     §3.8): here it is that of `python3`.
     DISTRIBUTED Ray (number_workers >= 2; DistributedTraining, ADR 0048): an indexed Job of N + 1 pods. Index 0
     is the HEAD (`ray start --head`, 0 CPU: tasks go to the workers, the head only carries the GCS and the
     user's program); the other pods join through the stable DNS name of the head (headless
     Service, distributed.prelude.sh.ftl) then wait for it to stop. The run's exit code is
     that of `python3` on the head; a failing worker makes the Job fail (backoffLimit 0).
     User values (module, file, parameters) between single quotes (`shq`). -->
<#-- The module launched: module_name, prefixed with package_name if it does not already carry it (same rule as
    dask). -->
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
<#-- /dev/shm = distributed.shmMb: the object store takes three quarters of it (75 MiB at least, Ray's floor). -->
<#assign rayStoreMb = [75, (distributed.shmMb * 3 / 4)?floor]?max>
RAY_STORE_BYTES=${(rayStoreMb * 1048576)?c}
graal_wait_dns "$GRAAL_COORDINATOR" || exit 3
HEAD_IP="$(graal_resolve "$GRAAL_COORDINATOR")"
if [ "$GRAAL_INDEX" != "0" ]; then
  echo "Ray worker $GRAAL_INDEX: joining head $HEAD_IP:$GRAAL_PORT ($GRAAL_CPUS CPU, object store $((RAY_STORE_BYTES / 1048576)) MiB)..."
  graal_wait_tcp "$GRAAL_COORDINATOR" "$GRAAL_PORT" || exit 3
  ray start --address="$HEAD_IP:$GRAAL_PORT" --node-ip-address="$POD_IP" \
    --num-cpus="$GRAAL_CPUS" --object-store-memory="$RAY_STORE_BYTES" \
    --disable-usage-stats --temp-dir=/tmp/ray || exit $?
  # The worker lives as long as the head answers; three missed probes in a row (6 s): the run is over.
  MISSED=0
  while [ "$MISSED" -lt 3 ]; do
    sleep 2
    if timeout 3 bash -c "exec 3<>/dev/tcp/$HEAD_IP/$GRAAL_PORT" 2>/dev/null; then MISSED=0; else MISSED=$((MISSED + 1)); fi
  done
  ray stop --force >/dev/null 2>&1 || true
  echo "Ray worker $GRAAL_INDEX: head stopped, done"
  exit 0
fi
echo "Ray head ($GRAAL_WORKERS worker(s) expected, object store $((RAY_STORE_BYTES / 1048576)) MiB)..."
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
        print(f"ray: {len(alive)} node(s) out of {want} after 600 s", file=sys.stderr, flush=True)
        sys.exit(3)
    time.sleep(2)
print(f"ray: {len(alive)} live nodes ({want} expected): " + ", ".join(sorted(n["NodeManagerAddress"] for n in alive)), flush=True)
ray.shutdown()
GRAAL_RAY_NODES
<#else>
<#assign lr = localRuntime>
echo "Local Ray (head in the pod, ${lr.cpus?c} CPU, object store ${lr.rayObjectStoreMb?c} MiB)..."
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
echo "ray: neither module_name nor file" >&2
false
</#if>
EXIT_CODE=$?
ray stop --force >/dev/null 2>&1 || true
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
