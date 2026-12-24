#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke of runtime-images/jvm-builder, under a simulated PSA restricted constraint (--cap-drop=ALL,
# no-new-privileges, WITHOUT --user), readOnlyRootFilesystem (--read-only; executable /tmp, HOME and
# /workspace as tmpfs like the emptyDirs) and WITHOUT NETWORK (--network none): that is the whole point of
# the image, compiling offline.
#   1. identity, tini as PID 1, curl, `mvn -v`, global settings;
#   2. `compile` init of lowcode's flink mode (§3.4): the seed/lowcode-flink project (the generator's
#      pom, original versions 1.17.0/3.0.0) compiles offline against Flink 1.20.5 thanks to the
#      "graal" profile; no byte written into the embedded repository;
#   3. a Beam 2.76.0 pipeline as a standalone jar (seed/beam), offline, then executed (DirectRunner);
#   4. if graal-rt-test/flink:1.20.5 exists: the compiled lowcode jar runs on the flink image
#      (`flink run -t local`, §3.9): the compile -> run chain of flink mode from end to end.
# Usage: runtime-images/jvm-builder/smoke.sh [image] [image flink]
set -euo pipefail

IMAGE=${1:-graal-rt-test/jvm-builder:17}
FLINK=${2:-graal-rt-test/flink:1.20.5}
RESTRICT=(--rm --cap-drop=ALL --security-opt=no-new-privileges)
here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
POD=(--network none --hostname localhost --read-only --tmpfs /tmp:exec --tmpfs /home/graal:uid=10001,gid=10001
     --tmpfs /workspace:uid=10001,gid=10001 -v "$here/seed:/src:ro")

step() { printf '\n== %s\n' "$*"; }
fail() { echo "FAILED: $*" >&2; exit 1; }

step "default identity (without --user)"
ids=$(docker run "${RESTRICT[@]}" "$IMAGE" sh -c 'echo "$(id -u):$(id -g)"')
[ "$ids" = "10001:10001" ] || fail "uid:gid = $ids"
echo "uid:gid = $ids"

step "tini en PID 1, curl, mvn -v, javac"
pid1=$(docker run "${RESTRICT[@]}" "$IMAGE" cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1"
docker run "${RESTRICT[@]}" "$IMAGE" curl --version | head -1
docker run "${RESTRICT[@]}" "${POD[@]}" "$IMAGE" sh -c 'mvn -v | head -3; javac -version'

step "compile init of lowcode's flink mode (§3.4), offline, read-only rootfs"
docker run "${RESTRICT[@]}" "${POD[@]}" "$IMAGE" sh -ec '
    cp -r /src/lowcode-flink /workspace/ && cd /workspace/lowcode-flink
    mvn -B -q clean package >/tmp/mvn.log 2>&1 || { tail -n 40 /tmp/mvn.log; exit 1; }
    ls -l target/pipeline-1.0-SNAPSHOT.jar >&2
    find "$HOME/.m2" -type f 2>/dev/null | wc -l | xargs -I{} echo "files written into ~/.m2: {}" >&2
    cat target/pipeline-1.0-SNAPSHOT.jar' > "$work/lowcode.jar"
unzip -l "$work/lowcode.jar" | grep -q 'FlinkPipeline.class' || fail "lowcode jar without FlinkPipeline.class"
echo "lowcode jar: $(stat -c %s "$work/lowcode.jar") bytes"

step "Beam 2.76.0 pipeline as a standalone jar, offline, then DirectRunner"
out=$(docker run "${RESTRICT[@]}" "${POD[@]}" "$IMAGE" sh -ec '
    cp -r /src/beam /workspace/ && cd /workspace/beam
    mvn -B -q clean package >/tmp/mvn.log 2>&1 || { tail -n 40 /tmp/mvn.log; exit 1; }
    ls -l target/beam-seed-1.jar >&2
    java -cp target/beam-seed-1.jar BeamPipeline --runner=DirectRunner 2>&1 | tail -n 3
    echo beam-ok')
grep -qx beam-ok <<<"$out" || { echo "$out"; fail "Beam"; }

if docker image inspect "$FLINK" >/dev/null 2>&1; then
    step "the compiled lowcode jar runs on $FLINK (flink run -t local, §3.9)"
    chmod a+r "$work/lowcode.jar"
    out=$(docker run "${RESTRICT[@]}" --network none --hostname localhost --read-only --tmpfs /tmp:exec \
          -v "$work/lowcode.jar:/workspace/files/pipeline.jar:ro" "$FLINK" \
          flink run -t local -c FlinkPipeline /workspace/files/pipeline.jar 2>&1 | grep -v 'Unknown module')
    echo "$out" | grep -E '^\|' | head -8
    grep -qE '^\| +be \| +2 \|$' <<<"$out" || { echo "$out" | tail -20; fail "execution on flink"; }
else
    echo "(image $FLINK missing: compile -> run step skipped)"
fi

printf '\nSMOKE OK : %s\n' "$IMAGE"
