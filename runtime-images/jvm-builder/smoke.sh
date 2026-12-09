#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke de runtime-images/jvm-builder, sous contrainte PSA restricted simulée (--cap-drop=ALL,
# no-new-privileges, SANS --user), readOnlyRootFilesystem (--read-only ; /tmp exécutable, HOME et
# /workspace en tmpfs comme les emptyDir) et SANS RÉSEAU (--network none) : c'est tout l'objet de
# l'image, compiler hors ligne.
#   1. identité, tini en PID 1, curl, `mvn -v`, settings globaux ;
#   2. init `compile` du mode flink de lowcode (§3.4) : le projet seed/lowcode-flink (le pom du
#      générateur, versions 1.17.0/3.0.0 d'origine) compile hors ligne contre Flink 1.20.5 grâce au
#      profil « graal » ; aucun octet écrit dans le dépôt embarqué ;
#   3. un pipeline Beam 2.76.0 en jar autonome (seed/beam), hors ligne, puis exécuté (DirectRunner) ;
#   4. si graal-rt-test/flink:1.20.5 existe : le jar lowcode compilé tourne sur l'image flink
#      (`flink run -t local`, §3.9) — la chaîne compile -> run du mode flink de bout en bout.
# Usage : runtime-images/jvm-builder/smoke.sh [image] [image flink]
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
fail() { echo "ÉCHEC : $*" >&2; exit 1; }

step "identité par défaut (sans --user)"
ids=$(docker run "${RESTRICT[@]}" "$IMAGE" sh -c 'echo "$(id -u):$(id -g)"')
[ "$ids" = "10001:10001" ] || fail "uid:gid = $ids"
echo "uid:gid = $ids"

step "tini en PID 1, curl, mvn -v, javac"
pid1=$(docker run "${RESTRICT[@]}" "$IMAGE" cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1"
docker run "${RESTRICT[@]}" "$IMAGE" curl --version | head -1
docker run "${RESTRICT[@]}" "${POD[@]}" "$IMAGE" sh -c 'mvn -v | head -3; javac -version'

step "init compile du mode flink de lowcode (§3.4), hors ligne, rootfs en lecture seule"
docker run "${RESTRICT[@]}" "${POD[@]}" "$IMAGE" sh -ec '
    cp -r /src/lowcode-flink /workspace/ && cd /workspace/lowcode-flink
    mvn -B -q clean package >/tmp/mvn.log 2>&1 || { tail -n 40 /tmp/mvn.log; exit 1; }
    ls -l target/pipeline-1.0-SNAPSHOT.jar >&2
    find "$HOME/.m2" -type f 2>/dev/null | wc -l | xargs -I{} echo "fichiers écrits dans ~/.m2 : {}" >&2
    cat target/pipeline-1.0-SNAPSHOT.jar' > "$work/lowcode.jar"
unzip -l "$work/lowcode.jar" | grep -q 'FlinkPipeline.class' || fail "jar lowcode sans FlinkPipeline.class"
echo "jar lowcode : $(stat -c %s "$work/lowcode.jar") octets"

step "pipeline Beam 2.76.0 en jar autonome, hors ligne, puis DirectRunner"
out=$(docker run "${RESTRICT[@]}" "${POD[@]}" "$IMAGE" sh -ec '
    cp -r /src/beam /workspace/ && cd /workspace/beam
    mvn -B -q clean package >/tmp/mvn.log 2>&1 || { tail -n 40 /tmp/mvn.log; exit 1; }
    ls -l target/beam-seed-1.jar >&2
    java -cp target/beam-seed-1.jar BeamPipeline --runner=DirectRunner 2>&1 | tail -n 3
    echo beam-ok')
grep -qx beam-ok <<<"$out" || { echo "$out"; fail "Beam"; }

if docker image inspect "$FLINK" >/dev/null 2>&1; then
    step "le jar lowcode compilé tourne sur $FLINK (flink run -t local, §3.9)"
    chmod a+r "$work/lowcode.jar"
    out=$(docker run "${RESTRICT[@]}" --network none --hostname localhost --read-only --tmpfs /tmp:exec \
          -v "$work/lowcode.jar:/workspace/files/pipeline.jar:ro" "$FLINK" \
          flink run -t local -c FlinkPipeline /workspace/files/pipeline.jar 2>&1 | grep -v 'Unknown module')
    echo "$out" | grep -E '^\|' | head -8
    grep -qE '^\| +be \| +2 \|$' <<<"$out" || { echo "$out" | tail -20; fail "exécution sur flink"; }
else
    echo "(image $FLINK absente : étape compile -> run sautée)"
fi

printf '\nSMOKE OK : %s\n' "$IMAGE"
