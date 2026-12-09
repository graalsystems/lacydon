#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke de runtime-images/beam-python, sous contrainte PSA restricted simulée (--cap-drop=ALL,
# no-new-privileges, SANS --user), readOnlyRootFilesystem (--read-only, /tmp exécutable, HOME et
# /workspace en tmpfs comme les emptyDir) et réseau coupé (--network none).
#   1. identité, tini en PID 1, curl, versions (Python, apache-beam, pandas — extra `dataframe` que le low-code
#      `beam` importe —, JRE) ;
#   2. la commande de la fiche §3.22 (Python, direct) sur le wordcount livré avec le SDK :
#      --runner=DirectRunner --direct_num_workers=2 --direct_running_mode=multi_processing ;
#   3. FlinkRunner par le serveur de jobs PRÉCHARGÉ (--flink_job_server_jar), Flink embarqué
#      (--flink_master=[local]) et harnais en LOOPBACK : sans réseau, rien n'est téléchargé.
#      Le chemin distribué (taskmanagers flink-beam, harnais PROCESS) est testé par
#      runtime-images/flink-beam/smoke.sh.
# Usage : runtime-images/beam-python/smoke.sh [image]   (défaut graal-rt-test/beam-python:2.76.0)
set -euo pipefail

IMAGE=${1:-graal-rt-test/beam-python:2.76.0}
RESTRICT=(--rm --cap-drop=ALL --security-opt=no-new-privileges)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

step() { printf '\n== %s\n' "$*"; }
fail() { echo "ÉCHEC : $*" >&2; exit 1; }

step "identité par défaut (sans --user)"
ids=$(docker run "${RESTRICT[@]}" "$IMAGE" sh -c 'echo "$(id -u):$(id -g)"')
[ "$ids" = "10001:10001" ] || fail "uid:gid = $ids"
echo "uid:gid = $ids"

step "tini en PID 1, curl, versions"
pid1=$(docker run "${RESTRICT[@]}" "$IMAGE" cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1"
docker run "${RESTRICT[@]}" "$IMAGE" curl --version | head -1
docker run "${RESTRICT[@]}" "$IMAGE" sh -c \
    'python3 --version; python3 -c "import apache_beam, boto3, pandas, apache_beam.dataframe.io; print(\"apache-beam\", apache_beam.__version__, \"pandas\", pandas.__version__)"; java -version 2>&1 | head -1; ls -l "$BEAM_FLINK_JOB_SERVER_JAR"'

printf 'to be or not to be\nthat is the question to be\n' > "$work/in.txt"
chmod -R a+rX "$work"
POD=(--network none --hostname localhost --read-only --tmpfs /tmp:exec --tmpfs /home/graal:uid=10001,gid=10001
     --tmpfs /workspace:uid=10001,gid=10001 -v "$work:/workspace/files:ro")
run() { # run <options du runner…> : wordcount du SDK, puis affiche les comptes
    docker run "${RESTRICT[@]}" "${POD[@]}" "$IMAGE" sh -ec '
        python3 -m apache_beam.examples.wordcount --input /workspace/files/in.txt \
            --output /workspace/out/counts "$@" >/tmp/run.log 2>&1 || { tail -n 40 /tmp/run.log; exit 1; }
        cat /workspace/out/counts* | sort' sh "$@"
}
check() { for w in 'be: 3' 'to: 3' 'question: 1'; do grep -qx "$w" <<<"$1" || fail "compte « $w » absent"; done; }

step "DirectRunner multi_processing (§3.22, Python direct)"
out=$(run --runner=DirectRunner --direct_num_workers=2 --direct_running_mode=multi_processing)
echo "$out" | tr '\n' ' '; echo
check "$out"

step "FlinkRunner : serveur de jobs préchargé, Flink embarqué, réseau coupé"
out=$(run --runner=FlinkRunner --flink_master='[local]' --flink_job_server_jar=/opt/beam/jars/beam-runners-flink-1.20-job-server-2.76.0.jar \
      --environment_type=LOOPBACK --parallelism=2)
echo "$out" | tr '\n' ' '; echo
check "$out"

printf '\nSMOKE OK : %s\n' "$IMAGE"
