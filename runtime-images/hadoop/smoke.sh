#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke of runtime-images/hadoop, under a simulated PSA restricted constraint (--cap-drop=ALL,
# no-new-privileges, WITHOUT --user), readOnlyRootFilesystem (--read-only, executable /tmp, HOME and
# /workspace as tmpfs like the emptyDirs) and network cut (--network none --hostname localhost:
# without network, the container name does not resolve and Hadoop fails before working).
#   1. identity, tini as PID 1, curl, `hadoop version`;
#   2. `hadoop` type (§3.18): `hadoop fs` on the local file system;
#   3. `mapreduce` type (§3.19): `hadoop jar <jar> <class>` in LOCAL mode, the wordcount of the
#      MapReduce examples, mapreduce.local.map.tasks.maximum=$GRAAL_CPUS, counts checked;
#   4. S3A present: a `hadoop fs -ls s3a://…` to a closed endpoint fails INSIDE S3A
#      (connection refused), not on "No FileSystem for scheme "s3a"".
# Sqoop is NOT in the image (incompatible with Hadoop 3.4, see the Dockerfile).
# Usage: runtime-images/hadoop/smoke.sh [image]   (default graal-rt-test/hadoop:3.4.3)
set -euo pipefail

IMAGE=${1:-graal-rt-test/hadoop:3.4.3}
RESTRICT=(--rm --cap-drop=ALL --security-opt=no-new-privileges)
POD=(--network none --hostname localhost --read-only --tmpfs /tmp:exec
     --tmpfs /home/graal:uid=10001,gid=10001 --tmpfs /workspace:uid=10001,gid=10001 -e GRAAL_CPUS=2)

step() { printf '\n== %s\n' "$*"; }
fail() { echo "FAILED: $*" >&2; exit 1; }

step "default identity (without --user)"
ids=$(docker run "${RESTRICT[@]}" "$IMAGE" sh -c 'echo "$(id -u):$(id -g)"')
[ "$ids" = "10001:10001" ] || fail "uid:gid = $ids"
echo "uid:gid = $ids"

step "tini en PID 1, curl, hadoop version"
pid1=$(docker run "${RESTRICT[@]}" "$IMAGE" cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1"
docker run "${RESTRICT[@]}" "$IMAGE" curl --version | head -1
# Output captured first: `docker run … | head -1` closed the pipe before the end of
# `hadoop version`, and the docker client exited in error ("write /dev/stdout: broken pipe")
# under pipefail: false failure measured on 2026-09-28.
ver=$(docker run "${RESTRICT[@]}" "${POD[@]}" "$IMAGE" hadoop version) || fail "hadoop version"
head -n 1 <<<"$ver" | grep -x 'Hadoop 3.4.3' || fail "version : $(head -n 1 <<<"$ver")"
docker run "${RESTRICT[@]}" "$IMAGE" sh -c '! command -v sqoop && echo "sqoop absent (intended)"'

step "hadoop type (§3.18): hadoop fs, read-only rootfs"
docker run "${RESTRICT[@]}" "${POD[@]}" "$IMAGE" sh -ec '
    hadoop fs -mkdir -p file:///workspace/d && hadoop fs -put -f /etc/hostname file:///workspace/d/
    hadoop fs -ls file:///workspace/d' | tail -1

step "type mapreduce (§3.19) : hadoop jar … wordcount, mode local"
out=$(docker run "${RESTRICT[@]}" "${POD[@]}" "$IMAGE" sh -ec '
    mkdir -p /workspace/in
    printf "to be or not to be\nthat is the question to be\n" > /workspace/in/a.txt
    hadoop jar "$HADOOP_HOME"/share/hadoop/mapreduce/hadoop-mapreduce-examples-3.4.3.jar wordcount \
        -Dmapreduce.framework.name=local -Dfs.defaultFS=file:/// \
        -Dmapreduce.local.map.tasks.maximum="$GRAAL_CPUS" \
        file:///workspace/in file:///workspace/out >/tmp/run.log 2>&1 || { tail -n 40 /tmp/run.log; exit 1; }
    grep -E "map input records|Reduce output records" /tmp/run.log | tr -s " " >&2
    cat /workspace/out/part-r-00000')
echo "$out" | tr '\t' '=' | tr '\n' ' '; echo
for w in 'be	3' 'to	3' 'question	1'; do grep -qxF "$w" <<<"$out" || fail "count '$w' missing"; done

step "S3A loaded (hadoop-aws + AWS SDK v2): failure expected INSIDE S3A, network cut"
out=$(docker run "${RESTRICT[@]}" "${POD[@]}" -e AWS_ACCESS_KEY_ID=smoke -e AWS_SECRET_ACCESS_KEY=smoke "$IMAGE" \
      timeout 120 hadoop fs -Dfs.s3a.endpoint=http://127.0.0.1:9 -Dfs.s3a.path.style.access=true \
      -Dfs.s3a.endpoint.region=us-east-1 -Dfs.s3a.attempts.maximum=1 -Dfs.s3a.retry.limit=1 \
      -ls s3a://graal-smoke/ 2>&1 || true)
grep -q 'No FileSystem for scheme' <<<"$out" && { echo "$out" | tail -5; fail "S3A missing"; }
grep -m1 -i -E 'refused|Unable to execute HTTP request|Unable to connect' <<<"$out" | cut -c1-200 \
    || { echo "$out" | tail -20; fail "S3A not reached"; }

printf '\nSMOKE OK : %s\n' "$IMAGE"
