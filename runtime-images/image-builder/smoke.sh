#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — image-builder (ADR 0097), sous contrainte PSA restricted simulée.
#
#   runtime-images/image-builder/smoke.sh [image]      (défaut : graal-rt-test/image-builder:0.22.1)
#
# Jamais de --user : on prouve l'identité PAR DÉFAUT (10001). --cap-drop=ALL, no-new-privileges, rootfs en
# lecture seule avec des tmpfs sur /tmp et HOME (les emptyDir du pod).
#
# Ce qui est vérifié : identité non-root, tini en PID 1, crane, jq, tar, curl présents ; puis le GESTE ENTIER du
# conteneur de poussée, hors ligne : une image de base fabriquée localement (crane, layout OCI servi par un
# registre jetable `crane registry serve` dans le conteneur lui-même), une couche ajoutée par `crane append`,
# des labels posés par `crane mutate`, et le digest relu. Aucun accès réseau sortant.
set -euo pipefail

IMAGE="${1:-graal-rt-test/image-builder:0.22.1}"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges --read-only
     --tmpfs /tmp:rw,exec,nosuid,mode=1777 --tmpfs /home/graal:rw,exec,nosuid,mode=1777 --network none)

docker run --rm "${PSA[@]}" --entrypoint /usr/bin/tini "$IMAGE" -g -- /bin/bash -c '
set -euo pipefail
[ "$(id -u)" = 10001 ] || { echo "uid $(id -u), attendu 10001" >&2; exit 1; }
crane version >/dev/null; jq --version >/dev/null; tar --help >/dev/null 2>&1; curl --version >/dev/null
[ "$(cat /proc/1/comm)" = tini ] || { echo "PID 1 : $(cat /proc/1/comm)" >&2; exit 1; }
cd /tmp
PORT=5555
crane registry serve --address "127.0.0.1:$PORT" >/tmp/registry.log 2>&1 &
for _ in $(seq 1 50); do curl -fsS "http://127.0.0.1:$PORT/v2/" >/dev/null 2>&1 && break; sleep 0.1; done
R="127.0.0.1:$PORT"
# Une « base » : une couche avec /home/graal (comme les images de runtime), poussée dans le registre jetable.
mkdir -p base/home/graal && echo base > base/home/graal/marker
tar -C base -cf base.tar home
crane append --insecure --oci-empty-base -f base.tar -t "$R/graal-runtime/python:test" >/dev/null
crane mutate --insecure "$R/graal-runtime/python:test" --env HOME=/home/graal -t "$R/graal-runtime/python:test" >/dev/null
# Le geste de runtime-build.run.sh.ftl : le site utilisateur, archivé seul, ajouté à la base, labels, digest.
mkdir -p layer/home/graal/.local/lib/python3.11/site-packages/demo && echo "x = 1" > layer/home/graal/.local/lib/python3.11/site-packages/demo/__init__.py
tar -C layer -cf layer.tar home/graal/.local
crane append --insecure -b "$R/graal-runtime/python:test" -f layer.tar -t "$R/graal-builds/acme/runtime-1:run-1" >/dev/null
crane mutate --insecure "$R/graal-builds/acme/runtime-1:run-1" --label systems.graal.build=run-1 -t "$R/graal-builds/acme/runtime-1:run-1" >/dev/null
DIGEST=$(crane digest --insecure "$R/graal-builds/acme/runtime-1:run-1")
[[ "$DIGEST" =~ ^sha256:[0-9a-f]{64}$ ]] || { echo "digest : $DIGEST" >&2; exit 1; }
[ "$(crane config --insecure "$R/graal-builds/acme/runtime-1@$DIGEST" | jq -r ".config.Labels[\"systems.graal.build\"]")" = run-1 ]
crane export --insecure "$R/graal-builds/acme/runtime-1@$DIGEST" - | tar -tf - | grep -qx "home/graal/.local/lib/python3.11/site-packages/demo/__init__.py"
[ "$(crane manifest --insecure "$R/graal-builds/acme/runtime-1@$DIGEST" | jq ".layers | length")" = 2 ]
echo "image : $R/graal-builds/acme/runtime-1@$DIGEST (2 couches)"
'
echo "SMOKE image-builder OK"
