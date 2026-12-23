#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke of runtime-images/beam-java, under a simulated PSA restricted constraint (--cap-drop=ALL,
# no-new-privileges, WITHOUT --user), readOnlyRootFilesystem (--read-only, executable /tmp and
# /workspace as tmpfs like the emptyDirs) and network cut (--network none).
#   1. identity, tini as PID 1, curl;
#   2. a real Beam pipeline (smoke/WordCountSmoke.java), compiled here by a pinned JDK 17 against
#      /opt/beam/lib extracted from the image, launched as in record §3.22:
#        a. DirectRunner, --targetParallelism=2;
#        b. FlinkRunner, --flinkMaster=[local] (Flink 1.20 mini-cluster in the driver: proves that the
#           Flink runner of the image works, without a cluster).
# Usage: runtime-images/beam-java/smoke.sh [image]   (default graal-rt-test/beam-java:2.76.0)
set -euo pipefail

IMAGE=${1:-graal-rt-test/beam-java:2.76.0}
JDK=eclipse-temurin:17.0.20.1_1-jdk-noble@sha256:f40e36986cce86a25d83ee8fb53694b87675203c1b4741f70f65f881f43358bb
RESTRICT=(--rm --cap-drop=ALL --security-opt=no-new-privileges)
here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

step() { printf '\n== %s\n' "$*"; }
fail() { echo "FAILED: $*" >&2; exit 1; }

step "default identity (without --user)"
ids=$(docker run "${RESTRICT[@]}" "$IMAGE" sh -c 'echo "$(id -u):$(id -g)"')
[ "$ids" = "10001:10001" ] || fail "uid:gid = $ids"
echo "uid:gid = $ids"

step "tini en PID 1, curl, JRE"
pid1=$(docker run "${RESTRICT[@]}" "$IMAGE" cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1"
docker run "${RESTRICT[@]}" "$IMAGE" curl --version | head -1
docker run "${RESTRICT[@]}" "$IMAGE" java -version 2>&1 | head -1
docker run "${RESTRICT[@]}" "$IMAGE" sh -c 'ls /opt/beam/lib | grep -E "^beam-(sdks-java-core|runners-direct-java|runners-flink-1.20)-2.76.0.jar$"'

step "compiling the test pipeline (pinned JDK 17, outside the image)"
mkdir -p "$work/files" "$work/classes"
tmp=$(docker create "$IMAGE"); docker cp -q "$tmp:/opt/beam/lib" "$work/lib"; docker rm "$tmp" >/dev/null
cp "$here/smoke/WordCountSmoke.java" "$work/"
docker run --rm --user "$(id -u):$(id -g)" -v "$work:/w" -w /w "$JDK" sh -ec '
    javac -d classes -cp "lib/*" WordCountSmoke.java
    jar --create --file files/smoke.jar -C classes .'
printf 'to be or not to be\nthat is the question to be\n' > "$work/files/in.txt"
chmod -R a+rX "$work/files"

POD=(--network none --hostname localhost --read-only --tmpfs /tmp:exec --tmpfs /home/graal:uid=10001,gid=10001
     --tmpfs /workspace:uid=10001,gid=10001 -v "$work/files:/workspace/files:ro")
run() { # run <runner options…>: runs the pipeline, prints the output file
    docker run "${RESTRICT[@]}" "${POD[@]}" "$IMAGE" sh -ec '
        java -cp "/workspace/files/smoke.jar:$BEAM_CLASSPATH" WordCountSmoke \
            --inputFile=/workspace/files/in.txt --output=/workspace/out/counts.txt "$@" >/tmp/run.log 2>&1 \
            || { tail -n 40 /tmp/run.log; exit 1; }
        sort /workspace/out/counts.txt' sh "$@"
}
check() { for w in be:3 to:3 question:1; do grep -qx "$w" <<<"$1" || fail "count $w missing"; done; }

step "DirectRunner (§3.22, Java direct)"
out=$(run --runner=DirectRunner --targetParallelism=2)
echo "$out" | tr '\n' ' '; echo
check "$out"

step "FlinkRunner, mini-cluster Flink 1.20 local ([local])"
out=$(run --runner=FlinkRunner --flinkMaster='[local]' --parallelism=2)
echo "$out" | tr '\n' ' '; echo
check "$out"

printf '\nSMOKE OK : %s\n' "$IMAGE"
