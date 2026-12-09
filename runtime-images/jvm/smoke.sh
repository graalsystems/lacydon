#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke de runtime-images/jvm, sous contrainte PSA restricted simulée : --cap-drop=ALL,
# no-new-privileges, SANS --user (on prouve l'identité par défaut de l'image), et, pour le run
# représentatif, --read-only (readOnlyRootFilesystem) avec /tmp, HOME et /workspace en tmpfs,
# comme les emptyDir du pod (§2.6).
#
# Les programmes de test (smoke/*.java) sont compilés ici par un JDK 21 épinglé, jamais dans
# l'image. Pekko et ses deux dépendances sont téléchargés de Maven Central, sha256 vérifiés.
#
# Usage : runtime-images/jvm/smoke.sh [image]   (défaut graal-rt-test/jvm:21)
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
fail() { echo "ÉCHEC : $*" >&2; exit 1; }
fetch() { # fetch <chemin maven> <sha256>
    local f; f="$work/lib/$(basename "$1")"
    curl -fsSL -o "$f" "$M2/$1"
    echo "$2  $f" | sha256sum -c --quiet - || fail "sha256 de $1"
}

step "identité par défaut (sans --user)"
ids=$(docker run "${RESTRICT[@]}" "$IMAGE" sh -c 'echo "$(id -u):$(id -g)"')
[ "$ids" = "10001:10001" ] || fail "uid:gid = $ids"
echo "uid:gid = $ids"

step "tini en PID 1, curl présent"
pid1=$(docker run "${RESTRICT[@]}" "$IMAGE" cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1"
docker run "${RESTRICT[@]}" "$IMAGE" curl --version | head -1
docker run "${RESTRICT[@]}" "$IMAGE" java -version

step "écritures : HOME, /tmp, /workspace oui ; / et /opt/java non"
docker run "${RESTRICT[@]}" "$IMAGE" sh -c \
    'touch "$HOME/x" /tmp/x /workspace/x && ! touch /x 2>/dev/null && ! touch /opt/java/openjdk/x 2>/dev/null && echo ok'

step "compilation des programmes de test (JDK 21 épinglé, hors image)"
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

# Contrat pod (§6.4) : command = tini -g -- /bin/sh /opt/graal/run/entrypoint.sh <rôle>, le
# fichier d'unseal sourcé, puis run.sh qui finit par exec <programme> "$@".
cat > "$work/run/entrypoint.sh" <<'EOF'
role=$1; shift
[ -r /var/run/graal/unsealed/env ] || { echo "unseal absent" >&2; exit 78; }
. /var/run/graal/unsealed/env
exec /bin/sh /opt/graal/run/run.sh "$role" "$@"
EOF
cat > "$work/run/run.sh" <<'EOF'
shift
exec java -XX:MaxRAMPercentage=70 -cp "/workspace/files/smoke.jar:/workspace/files/lib/*" "$@"
EOF
chmod 0555 "$work/run/"*.sh
cat > "$work/unsealed/env" <<'EOF'
export GRAAL_SMOKE='valeur avec '\''apostrophe'\'''
EOF
cp -r "$work/lib" "$work/files/lib"

POD=(--cap-drop=ALL --security-opt=no-new-privileges --read-only --memory=512m
     --tmpfs /tmp --tmpfs /home/graal:uid=10001,gid=10001 --tmpfs /workspace:uid=10001,gid=10001
     -v "$work/files:/workspace/files:ro" -v "$work/run:/opt/graal/run:ro"
     -v "$work/unsealed:/var/run/graal/unsealed:ro"
     --entrypoint /usr/bin/tini "$IMAGE" -g -- /bin/sh /opt/graal/run/entrypoint.sh driver)

step "run représentatif (readOnlyRootFilesystem, contrat pod) : calcul parallèle"
out=$(docker run --rm "${POD[@]}" Smoke compute)
echo "$out"
grep -qx 'primes<=200000=17984' <<<"$out" || fail "calcul faux"
heap=$(sed -n 's/^maxHeapMiB=//p' <<<"$out")
[ "$heap" -gt 300 ] && [ "$heap" -le 360 ] || fail "tas $heap MiB : MaxRAMPercentage=70 de 512 MiB attendu"
grep -qx 'user.name=graal' <<<"$out" || fail "user.name"

step "run représentatif : Apache Pekko (akka-data-pipeline, §3.25)"
out=$(docker run --rm "${POD[@]}" PekkoSmoke)
echo "$out" | grep -v '^\[' || true
grep -qx 'pekko-sum=500500' <<<"$out" || fail "Pekko"

step "code de sortie de l'enfant rendu par tini"
set +e; docker run --rm "${POD[@]}" Smoke exit 3 >/dev/null; rc=$?; set -e
[ "$rc" = 3 ] || fail "code $rc au lieu de 3"
echo "exit 3 -> $rc"

step "SIGTERM relayé par tini (docker stop) : arrêt rapide, crochet d'arrêt exécuté, code 143"
docker run -d --name "$sig" "${POD[@]}" Smoke sleep >/dev/null
for _ in $(seq 1 50); do docker logs "$sig" 2>/dev/null | grep -q ready && break; sleep 0.2; done
t0=$(date +%s%N); docker stop -t 10 "$sig" >/dev/null; t1=$(date +%s%N)
rc=$(docker inspect -f '{{.State.ExitCode}}' "$sig")
ms=$(( (t1 - t0) / 1000000 ))
docker logs "$sig" | grep -q shutdown-hook || fail "crochet d'arrêt absent"
[ "$rc" = 143 ] && [ "$ms" -lt 5000 ] || fail "arrêt en $ms ms, code $rc"
echo "arrêt en $ms ms, code $rc"

step "unseal absent : sortie 78 (contrat de l'entrypoint)"
set +e
docker run --rm --cap-drop=ALL --security-opt=no-new-privileges --read-only \
    -v "$work/run:/opt/graal/run:ro" --entrypoint /usr/bin/tini "$IMAGE" \
    -g -- /bin/sh /opt/graal/run/entrypoint.sh driver Smoke 2>/dev/null
rc=$?; set -e
[ "$rc" = 78 ] || fail "code $rc au lieu de 78"
echo "code $rc"

printf '\nSMOKE OK : %s\n' "$IMAGE"
