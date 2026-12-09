#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke de runtime-images/flink-beam, sous contrainte PSA restricted simulée (--cap-drop=ALL,
# no-new-privileges, SANS --user) et readOnlyRootFilesystem (--read-only ; /tmp exécutable, HOME en
# tmpfs ; /workspace sur un volume partagé, comme le seraient les données du run).
#   1. identité, tini en PID 1, curl, versions (Flink, Python, apache-beam, boot) ;
#   2. Beam Python en DirectRunner dans l'image (le SDK du taskmanager fonctionne) ;
#   3. le chemin de la fiche §3.22 « Python, flink », en vrai, sur un réseau Docker :
#        jobmanager  = image `flink` (jobmanager.sh start-foreground, session),
#        taskmanager = CETTE image (taskmanager.sh start-foreground),
#        pilote      = image `beam-python` : FlinkRunner, --flink_job_server_jar préchargé,
#                      --environment_type=PROCESS, --environment_config={"command":"/opt/apache/beam/boot"} ;
#      le taskmanager lance donc les harnais SDK Python par `boot` sous uid 10001, rootfs en
#      lecture seule. Réseau Docker interne (--internal) : aucun accès extérieur, comme graal-run.
#      --flink_submit_uber_jar : les artefacts du pipeline (session picklée, dépendances) partent
#      DANS le jar soumis à l'API REST du jobmanager. Sans lui, le serveur de jobs du pilote les
#      range dans SON /tmp et le taskmanager, dans un autre pod, ne les trouve pas
#      (FileNotFoundException …/pickled_main_session, mesuré le 2026-09-28).
# Prérequis : graal-rt-test/flink:1.20.5 et graal-rt-test/beam-python:2.76.0 construits.
# Usage : runtime-images/flink-beam/smoke.sh [image] [image flink] [image beam-python]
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
fail() { echo "ÉCHEC : $*" >&2; exit 1; }
for i in "$FLINK" "$DRIVER"; do docker image inspect "$i" >/dev/null 2>&1 || fail "image $i absente (la construire d'abord)"; done

step "identité par défaut (sans --user)"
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
    test -x /opt/apache/beam/boot && echo "boot présent"; ls /opt/flink/plugins/s3-fs-hadoop'
d=$(docker run --rm "$DRIVER" python3 -c 'import sys, apache_beam; print(sys.version.split()[0], apache_beam.__version__)')
t=$(docker run --rm "$IMAGE" python3 -c 'import sys, apache_beam; print(sys.version.split()[0], apache_beam.__version__)')
[ "$d" = "$t" ] || fail "pilote ($d) et taskmanager ($t) n'ont pas le même Python/Beam"
echo "pilote et taskmanager : Python/Beam $t"

step "Beam Python DirectRunner dans l'image (rootfs en lecture seule, réseau coupé)"
docker run --rm "${RESTRICT[@]}" "${RO[@]}" --network none --hostname localhost --tmpfs /workspace:uid=10001,gid=10001 "$IMAGE" sh -ec '
    printf "to be or not to be\n" > /workspace/in.txt
    python3 -m apache_beam.examples.wordcount --input /workspace/in.txt --output /workspace/c \
        --runner=DirectRunner >/tmp/run.log 2>&1 || { tail -n 30 /tmp/run.log; exit 1; }
    cat /workspace/c* | sort | tr "\n" " "; echo' | tee /dev/stderr | grep -q 'be: 2' || fail "DirectRunner"

step "jobmanager (flink) + taskmanager (flink-beam) + pilote (beam-python), harnais PROCESS"
docker network create --internal "$net" >/dev/null
docker volume create "$vol" >/dev/null
# Le volume est créé vide et monté d'abord sur /workspace de l'image, qui appartient à 10001 :
# Docker y recopie ce répertoire et son propriétaire, le volume devient inscriptible par 10001.
docker run --rm "${RESTRICT[@]}" -v "$vol:/workspace" "$IMAGE" sh -c \
    'printf "to be or not to be\nthat is the question to be\n" > /workspace/in.txt'
# jobmanager.sh : « -D » séparé de sa valeur (collé, il serait lu comme le nom d'hôte).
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
[ -n "$ok" ] || { docker logs --tail 30 "$tag-jm"; docker logs --tail 30 "$tag-tm"; fail "cluster pas prêt"; }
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
[ "$rc" = 0 ] || { docker logs --tail 60 "$tag-tm" 2>&1 | grep -v 'Unknown module'; fail "pipeline sur Flink (code $rc)"; }
out=$(docker run --rm "${RESTRICT[@]}" -v "$vol:/workspace" "$IMAGE" sh -c 'cat /workspace/out/counts* | sort')
echo "$out" | tr '\n' ' '; echo
for w in 'be: 3' 'to: 3' 'question: 1'; do grep -qx "$w" <<<"$out" || fail "compte « $w » absent"; done
docker logs "$tag-tm" 2>&1 | grep -m2 -E 'boot|sdk_worker|Starting worker|Python' | cut -c1-200 || true
docker exec "$tag-jm" curl -fsS localhost:8081/jobs/overview | grep -o '"state":"[A-Z]*"' | sort | uniq -c

printf '\nSMOKE OK : %s\n' "$IMAGE"
