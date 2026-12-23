#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke of runtime-images/jvm, under a simulated PSA restricted constraint: --cap-drop=ALL,
# no-new-privileges, WITHOUT --user (we prove the default identity of the image), and, for the
# representative run, --read-only (readOnlyRootFilesystem) with /tmp, HOME and /workspace as tmpfs,
# like the pod's emptyDirs (§2.6).
#
# The test programs (smoke/*.java) are compiled here by a pinned JDK 21, never in
# the image. Pekko and its two dependencies are downloaded from Maven Central, sha256 verified.
#
# Usage: runtime-images/jvm/smoke.sh [image]   (default graal-rt-test/jvm:21)
set -euo pipefail

IMAGE=${1:-graal-rt-test/jvm:21}
JDK=eclipse-temurin:21.0.12.1_1-jdk-noble@sha256:d1eb0297924c2d5a37ba7042a59ae84a3487e086b077ac054019a423767d4311
M2=https://repo1.maven.org/maven2
RESTRICT=(--rm --cap-drop=ALL --security-opt=no-new-privileges)
here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d)
sig=graal-rt-test-jvm-sig-$$
trap 'docker rm -f "$sig" >/dev/null 2>&1 || true; rm -rf "$work"' EXIT

step() { printf '\n== %s\n' "$*"; }
fail() { echo "FAILED: $*" >&2; exit 1; }
fetch() { # fetch <maven path> <sha256>
    local f; f="$work/lib/$(basename "$1")"
    curl -fsSL -o "$f" "$M2/$1"
    echo "$2  $f" | sha256sum -c --quiet - || fail "sha256 of $1"
}

step "default identity (without --user)"
ids=$(docker run "${RESTRICT[@]}" "$IMAGE" sh -c 'echo "$(id -u):$(id -g)"')
[ "$ids" = "10001:10001" ] || fail "uid:gid = $ids"
echo "uid:gid = $ids"

step "tini as PID 1, curl present"
pid1=$(docker run "${RESTRICT[@]}" "$IMAGE" cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1"
docker run "${RESTRICT[@]}" "$IMAGE" curl --version | head -1
docker run "${RESTRICT[@]}" "$IMAGE" java -version

step "writes: HOME, /tmp, /workspace yes; / and /opt/java no"
docker run "${RESTRICT[@]}" "$IMAGE" sh -c \
    'touch "$HOME/x" /tmp/x /workspace/x && ! touch /x 2>/dev/null && ! touch /opt/java/openjdk/x 2>/dev/null && echo ok'

step "compiling the test programs (pinned JDK 21, outside the image)"
mkdir -p "$work/lib" "$work/classes" "$work/files" "$work/run" "$work/unsealed"
fetch org/apache/pekko/pekko-actor_2.13/1.7.0/pekko-actor_2.13-1.7.0.jar \
    9e1623a5f3d7bd3aca185977d6d84ee9e69eeaf9022b2a315c6d98a7ffdda6a6
fetch org/scala-lang/scala-library/2.13.18/scala-library-2.13.18.jar \
    4e85d96ff7bc7dc627985523c3541b9917aaa08e956391380c42db21a2c4e5a0
fetch com/typesafe/config/1.4.9/config-1.4.9.jar \
    47d13e3196c84f2a8ccd014ae563738c3da5b7406b38e03505ec0601a2f4fc37
cp "$here"/smoke/*.java "$work/"
docker run --rm --user "$(id -u):$(id -g)" -v "$work:/w" -w /w "$JDK" sh -ec '
    javac -d classes -cp "lib/*" Smoke.java PekkoSmoke.java
    jar --create --file files/smoke.jar --main-class Smoke -C classes .'

# Pod contract (§6.4): command = tini -g -- /bin/sh /opt/graal/run/entrypoint.sh <role>, the
# unseal file sourced, then run.sh, which ends with exec <program> "$@".
cat > "$work/run/entrypoint.sh" <<'EOF'
role=$1; shift
[ -r /var/run/graal/unsealed/env ] || { echo "unseal missing" >&2; exit 78; }
. /var/run/graal/unsealed/env
exec /bin/sh /opt/graal/run/run.sh "$role" "$@"
EOF
cat > "$work/run/run.sh" <<'EOF'
shift
exec java -XX:MaxRAMPercentage=70 -cp "/workspace/files/smoke.jar:/workspace/files/lib/*" "$@"
EOF
chmod 0555 "$work/run/"*.sh
cat > "$work/unsealed/env" <<'EOF'
export GRAAL_SMOKE='value with '\''apostrophe'\'''
EOF
cp -r "$work/lib" "$work/files/lib"

POD=(--cap-drop=ALL --security-opt=no-new-privileges --read-only --memory=512m
     --tmpfs /tmp --tmpfs /home/graal:uid=10001,gid=10001 --tmpfs /workspace:uid=10001,gid=10001
     -v "$work/files:/workspace/files:ro" -v "$work/run:/opt/graal/run:ro"
     -v "$work/unsealed:/var/run/graal/unsealed:ro"
     --entrypoint /usr/bin/tini "$IMAGE" -g -- /bin/sh /opt/graal/run/entrypoint.sh driver)

step "representative run (readOnlyRootFilesystem, pod contract): parallel computation"
out=$(docker run --rm "${POD[@]}" Smoke compute)
echo "$out"
grep -qx 'primes<=200000=17984' <<<"$out" || fail "wrong computation"
heap=$(sed -n 's/^maxHeapMiB=//p' <<<"$out")
[ "$heap" -gt 300 ] && [ "$heap" -le 360 ] || fail "heap $heap MiB: expected MaxRAMPercentage=70 of 512 MiB"
grep -qx 'user.name=graal' <<<"$out" || fail "user.name"

step "representative run: Apache Pekko (akka-data-pipeline, §3.25)"
out=$(docker run --rm "${POD[@]}" PekkoSmoke)
echo "$out" | grep -v '^\[' || true
grep -qx 'pekko-sum=500500' <<<"$out" || fail "Pekko"

step "child exit code returned by tini"
set +e; docker run --rm "${POD[@]}" Smoke exit 3 >/dev/null; rc=$?; set -e
[ "$rc" = 3 ] || fail "code $rc instead of 3"
echo "exit 3 -> $rc"

step "SIGTERM relayed by tini (docker stop): fast stop, shutdown hook run, code 143"
docker run -d --name "$sig" "${POD[@]}" Smoke sleep >/dev/null
for _ in $(seq 1 50); do docker logs "$sig" 2>/dev/null | grep -q ready && break; sleep 0.2; done
t0=$(date +%s%N); docker stop -t 10 "$sig" >/dev/null; t1=$(date +%s%N)
rc=$(docker inspect -f '{{.State.ExitCode}}' "$sig")
ms=$(( (t1 - t0) / 1000000 ))
docker logs "$sig" | grep -q shutdown-hook || fail "shutdown hook missing"
[ "$rc" = 143 ] && [ "$ms" -lt 5000 ] || fail "stopped in $ms ms, code $rc"
echo "stopped in $ms ms, code $rc"

step "unseal missing: exit 78 (entrypoint contract)"
set +e
docker run --rm --cap-drop=ALL --security-opt=no-new-privileges --read-only \
    -v "$work/run:/opt/graal/run:ro" --entrypoint /usr/bin/tini "$IMAGE" \
    -g -- /bin/sh /opt/graal/run/entrypoint.sh driver Smoke 2>/dev/null
rc=$?; set -e
[ "$rc" = 78 ] || fail "code $rc instead of 78"
echo "code $rc"

printf '\nSMOKE OK : %s\n' "$IMAGE"
