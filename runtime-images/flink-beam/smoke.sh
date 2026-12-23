#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke of runtime-images/flink-beam, under a simulated PSA restricted constraint (--cap-drop=ALL,
# no-new-privileges, WITHOUT --user) and readOnlyRootFilesystem (--read-only; executable /tmp, HOME as
# tmpfs; /workspace on a shared volume, as the run data would be).
#   1. identity, tini as PID 1, curl, versions (Flink, Python, apache-beam, boot);
#   2. Beam Python with DirectRunner in the image (the taskmanager's SDK works);
#   3. the path of record §3.22 "Python, flink", for real, on a Docker network:
#        jobmanager  = `flink` image (jobmanager.sh start-foreground, session),
#        taskmanager = THIS image (taskmanager.sh start-foreground),
#        driver      = `beam-python` image: FlinkRunner, preloaded --flink_job_server_jar,
#                      --environment_type=PROCESS, --environment_config={"command":"/opt/apache/beam/boot"};
#      so the taskmanager launches the Python SDK harnesses through `boot` under uid 10001, rootfs
#      read only. Internal Docker network (--internal): no external access, like graal-run.
#      --flink_submit_uber_jar: the pipeline artifacts (pickled session, dependencies) go
#      INTO the jar submitted to the jobmanager's REST API. Without it, the driver's job server
#      puts them in ITS /tmp and the taskmanager, in another pod, does not find them
#      (FileNotFoundException …/pickled_main_session, measured on 2026-09-28).
# Prerequisites: graal-rt-test/flink:1.20.5 and graal-rt-test/beam-python:2.76.0 built.
# Usage: runtime-images/flink-beam/smoke.sh [image] [image flink] [image beam-python]
set -euo pipefail

IMAGE=${1:-graal-rt-test/flink-beam:1.20.5-beam2.76.0}
FLINK=${2:-graal-rt-test/flink:1.20.5}
DRIVER=${3:-graal-rt-test/beam-python:2.76.0}
RESTRICT=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only --tmpfs /tmp:exec --tmpfs /home/graal:uid=10001,gid=10001)
tag=graal-rt-test-fb-$$
net=$tag-net
vol=$tag-ws
cleanup() {
    docker rm -f "$tag-jm" "$tag-tm" >/dev/null 2>&1 || true
    docker network rm "$net" >/dev/null 2>&1 || true
    docker volume rm "$vol" >/dev/null 2>&1 || true
}
trap cleanup EXIT

step() { printf '\n== %s\n' "$*"; }
fail() { echo "FAILED: $*" >&2; exit 1; }
for i in "$FLINK" "$DRIVER"; do docker image inspect "$i" >/dev/null 2>&1 || fail "image $i missing (build it first)"; done

step "default identity (without --user)"
ids=$(docker run --rm "${RESTRICT[@]}" "$IMAGE" sh -c 'echo "$(id -u):$(id -g)"')
[ "$ids" = "10001:10001" ] || fail "uid:gid = $ids"
echo "uid:gid = $ids"

step "tini en PID 1, curl, versions"
pid1=$(docker run --rm "${RESTRICT[@]}" "$IMAGE" cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1"
docker run --rm "${RESTRICT[@]}" "$IMAGE" curl --version | head -1
docker run --rm "${RESTRICT[@]}" "$IMAGE" sh -c '
    flink --version 2>&1 | grep -v "Unknown module"
    python3 -c "import apache_beam; print(\"apache-beam\", apache_beam.__version__)"
    test -x /opt/apache/beam/boot && echo "boot present"; ls /opt/flink/plugins/s3-fs-hadoop'
d=$(docker run --rm "$DRIVER" python3 -c 'import sys, apache_beam; print(sys.version.split()[0], apache_beam.__version__)')
t=$(docker run --rm "$IMAGE" python3 -c 'import sys, apache_beam; print(sys.version.split()[0], apache_beam.__version__)')
[ "$d" = "$t" ] || fail "driver ($d) and taskmanager ($t) do not have the same Python/Beam"
echo "driver and taskmanager: Python/Beam $t"

step "Beam Python DirectRunner in the image (read-only rootfs, network cut)"
docker run --rm "${RESTRICT[@]}" "${RO[@]}" --network none --hostname localhost --tmpfs /workspace:uid=10001,gid=10001 "$IMAGE" sh -ec '
    printf "to be or not to be\n" > /workspace/in.txt
    python3 -m apache_beam.examples.wordcount --input /workspace/in.txt --output /workspace/c \
        --runner=DirectRunner >/tmp/run.log 2>&1 || { tail -n 30 /tmp/run.log; exit 1; }
    cat /workspace/c* | sort | tr "\n" " "; echo' | tee /dev/stderr | grep -q 'be: 2' || fail "DirectRunner"

step "jobmanager (flink) + taskmanager (flink-beam) + driver (beam-python), PROCESS harness"
docker network create --internal "$net" >/dev/null
docker volume create "$vol" >/dev/null
# The volume is created empty and first mounted on /workspace of the image, which belongs to 10001:
# Docker copies that directory and its owner into it, the volume becomes writable by 10001.
docker run --rm "${RESTRICT[@]}" -v "$vol:/workspace" "$IMAGE" sh -c \
    'printf "to be or not to be\nthat is the question to be\n" > /workspace/in.txt'
# jobmanager.sh: "-D" separated from its value (joined, it would be read as the host name).
docker run -d --name "$tag-jm" --network "$net" --network-alias jm --hostname jm "${RESTRICT[@]}" "${RO[@]}" \
    "$FLINK" jobmanager.sh start-foreground -D jobmanager.rpc.address=jm \
    -D jobmanager.memory.process.size=1024m >/dev/null
docker run -d --name "$tag-tm" --network "$net" --network-alias tm --hostname tm "${RESTRICT[@]}" "${RO[@]}" \
    -v "$vol:/workspace" "$IMAGE" taskmanager.sh start-foreground -Djobmanager.rpc.address=jm \
    -Dtaskmanager.numberOfTaskSlots=2 -Dtaskmanager.memory.process.size=1536m >/dev/null
ok=""
for _ in $(seq 1 90); do
    if docker exec "$tag-jm" curl -fsS localhost:8081/overview 2>/dev/null | grep -q '"taskmanagers":1'; then ok=1; break; fi
    sleep 1
done
[ -n "$ok" ] || { docker logs --tail 30 "$tag-jm"; docker logs --tail 30 "$tag-tm"; fail "cluster not ready"; }
docker exec "$tag-jm" curl -fsS localhost:8081/overview; echo
set +e
docker run --rm --network "$net" "${RESTRICT[@]}" "${RO[@]}" -v "$vol:/workspace" "$DRIVER" sh -ec '
    python3 -m apache_beam.examples.wordcount --input /workspace/in.txt --output /workspace/out/counts \
        --runner=FlinkRunner --flink_master=jm:8081 --parallelism=2 --flink_submit_uber_jar \
        --flink_job_server_jar="$BEAM_FLINK_JOB_SERVER_JAR" \
        --environment_type=PROCESS --environment_config="{\"command\":\"/opt/apache/beam/boot\"}" \
        >/tmp/run.log 2>&1 || { tail -n 60 /tmp/run.log; exit 1; }'
rc=$?
set -e
[ "$rc" = 0 ] || { docker logs --tail 60 "$tag-tm" 2>&1 | grep -v 'Unknown module'; fail "pipeline on Flink (code $rc)"; }
out=$(docker run --rm "${RESTRICT[@]}" -v "$vol:/workspace" "$IMAGE" sh -c 'cat /workspace/out/counts* | sort')
echo "$out" | tr '\n' ' '; echo
for w in 'be: 3' 'to: 3' 'question: 1'; do grep -qx "$w" <<<"$out" || fail "count '$w' missing"; done
docker logs "$tag-tm" 2>&1 | grep -m2 -E 'boot|sdk_worker|Starting worker|Python' | cut -c1-200 || true
docker exec "$tag-jm" curl -fsS localhost:8081/jobs/overview | grep -o '"state":"[A-Z]*"' | sort | uniq -c

printf '\nSMOKE OK : %s\n' "$IMAGE"
