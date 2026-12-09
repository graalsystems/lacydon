#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke de runtime-images/hadoop, sous contrainte PSA restricted simulée (--cap-drop=ALL,
# no-new-privileges, SANS --user), readOnlyRootFilesystem (--read-only, /tmp exécutable, HOME et
# /workspace en tmpfs comme les emptyDir) et réseau coupé (--network none --hostname localhost :
# sans réseau, le nom du conteneur ne se résout pas et Hadoop échoue avant de travailler).
#   1. identité, tini en PID 1, curl, `hadoop version` ;
#   2. type `hadoop` (§3.18) : `hadoop fs` sur le système de fichiers local ;
#   3. type `mapreduce` (§3.19) : `hadoop jar <jar> <classe>` en mode LOCAL — le wordcount des
#      exemples MapReduce, mapreduce.local.map.tasks.maximum=$GRAAL_CPUS, comptes vérifiés ;
#   4. S3A présent : un `hadoop fs -ls s3a://…` vers un point d'accès fermé échoue DANS S3A
#      (connexion refusée), pas sur « No FileSystem for scheme "s3a" ».
# Sqoop n'est PAS dans l'image (incompatible avec Hadoop 3.4, voir le Dockerfile).
# Usage : runtime-images/hadoop/smoke.sh [image]   (défaut graal-rt-test/hadoop:3.4.3)
set -euo pipefail

IMAGE=${1:-graal-rt-test/hadoop:3.4.3}
RESTRICT=(--rm --cap-drop=ALL --security-opt=no-new-privileges)
POD=(--network none --hostname localhost --read-only --tmpfs /tmp:exec
     --tmpfs /home/graal:uid=10001,gid=10001 --tmpfs /workspace:uid=10001,gid=10001 -e GRAAL_CPUS=2)

step() { printf '\n== %s\n' "$*"; }
fail() { echo "ÉCHEC : $*" >&2; exit 1; }

step "identité par défaut (sans --user)"
ids=$(docker run "${RESTRICT[@]}" "$IMAGE" sh -c 'echo "$(id -u):$(id -g)"')
[ "$ids" = "10001:10001" ] || fail "uid:gid = $ids"
echo "uid:gid = $ids"

step "tini en PID 1, curl, hadoop version"
pid1=$(docker run "${RESTRICT[@]}" "$IMAGE" cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1"
docker run "${RESTRICT[@]}" "$IMAGE" curl --version | head -1
# Sortie capturée d'abord : `docker run … | head -1` fermait le tube avant la fin de
# `hadoop version`, et le client docker sortait en erreur (« write /dev/stdout: broken pipe »)
# sous pipefail — faux échec mesuré le 2026-09-28.
ver=$(docker run "${RESTRICT[@]}" "${POD[@]}" "$IMAGE" hadoop version) || fail "hadoop version"
head -n 1 <<<"$ver" | grep -x 'Hadoop 3.4.3' || fail "version : $(head -n 1 <<<"$ver")"
docker run "${RESTRICT[@]}" "$IMAGE" sh -c '! command -v sqoop && echo "sqoop absent (voulu)"'

step "type hadoop (§3.18) : hadoop fs, rootfs en lecture seule"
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
for w in 'be	3' 'to	3' 'question	1'; do grep -qxF "$w" <<<"$out" || fail "compte « $w » absent"; done

step "S3A chargé (hadoop-aws + SDK AWS v2) : échec attendu DANS S3A, réseau coupé"
out=$(docker run "${RESTRICT[@]}" "${POD[@]}" -e AWS_ACCESS_KEY_ID=smoke -e AWS_SECRET_ACCESS_KEY=smoke "$IMAGE" \
      timeout 120 hadoop fs -Dfs.s3a.endpoint=http://127.0.0.1:9 -Dfs.s3a.path.style.access=true \
      -Dfs.s3a.endpoint.region=us-east-1 -Dfs.s3a.attempts.maximum=1 -Dfs.s3a.retry.limit=1 \
      -ls s3a://graal-smoke/ 2>&1 || true)
grep -q 'No FileSystem for scheme' <<<"$out" && { echo "$out" | tail -5; fail "S3A absent"; }
grep -m1 -i -E 'refused|Unable to execute HTTP request|Unable to connect' <<<"$out" | cut -c1-200 \
    || { echo "$out" | tail -20; fail "S3A pas atteint"; }

printf '\nSMOKE OK : %s\n' "$IMAGE"
