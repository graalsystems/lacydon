#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke de runtime-images/knime, sous contrainte PSA restricted simulée (--cap-drop=ALL,
# no-new-privileges, SANS --user), readOnlyRootFilesystem (--read-only, /tmp exécutable, HOME et
# /workspace en tmpfs comme les emptyDir) et réseau coupé (--network none --hostname localhost).
#   1. identité, tini en PID 1, curl, installation en lecture seule ;
#   2. batch SANS workflow : l'application de batch démarre (OSGi, zone de configuration dans HOME)
#      et refuse proprement (code 2, « No workflow file or directory given ») — pas de plantage du
#      lanceur ni d'IHM ;
#   3. batch AVEC un vrai workflow : un exemple livré dans l'archive KNIME (knime-workspace.zip,
#      « Basic Examples/CountIf and SumIf »), empaqueté en .knwf et lancé avec la commande de la fiche
#      §3.14 (-reset -nosave -workflowFile=… -preferences=… -vmargs -Xmx…) ; code 0 attendu.
# Usage : runtime-images/knime/smoke.sh [image]   (défaut graal-rt-test/knime:5.8.4)
set -euo pipefail

IMAGE=${1:-graal-rt-test/knime:5.8.4}
WORKFLOW="Example Workflows/Basic Examples/CountIf and SumIf"
RESTRICT=(--rm --cap-drop=ALL --security-opt=no-new-privileges)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
POD=(--network none --hostname localhost --read-only --tmpfs /tmp:exec
     --tmpfs /home/graal:uid=10001,gid=10001 --tmpfs /workspace:uid=10001,gid=10001)
BATCH=(knime -nosplash -consoleLog -data /workspace/knime-workspace
       -application org.knime.product.KNIME_BATCH_APPLICATION)

step() { printf '\n== %s\n' "$*"; }
fail() { echo "ÉCHEC : $*" >&2; exit 1; }

step "identité par défaut (sans --user)"
ids=$(docker run "${RESTRICT[@]}" "$IMAGE" sh -c 'echo "$(id -u):$(id -g)"')
[ "$ids" = "10001:10001" ] || fail "uid:gid = $ids"
echo "uid:gid = $ids"

step "tini en PID 1, curl, installation en lecture seule pour 10001"
pid1=$(docker run "${RESTRICT[@]}" "$IMAGE" cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1"
docker run "${RESTRICT[@]}" "$IMAGE" curl --version | head -1
docker run "${RESTRICT[@]}" "$IMAGE" sh -c '! touch /opt/knime/x 2>/dev/null && ! touch /opt/knime/configuration/x 2>/dev/null \
    && grep -x -- "--launcher.appendVmargs" /opt/knime/knime.ini && ls /opt/knime/plugins | grep -m1 "org.knime.binary.jre"'

step "batch sans workflow : démarre et refuse proprement"
set +e
# Les options de la fiche §3.14 SANS -workflowFile. Sans AUCUNE option, le BatchExecutor de
# KNIME 5.8 affiche l'usage et sort en 0 (mesuré le 2026-09-28) : ce n'est pas un refus. Avec
# des options mais sans workflow, il doit sortir en 2 (« parameters are wrong or missing »).
out=$(docker run "${RESTRICT[@]}" "${POD[@]}" "$IMAGE" timeout 300 "${BATCH[@]}" -reset -nosave 2>&1); rc=$?
set -e
echo "$out" | grep -v -E '^\s*$' | grep -v -E '^(--add-|-D|-X)' | tail -n 3
echo "code de sortie : $rc"
[ "$rc" = 2 ] || fail "code $rc sans workflow, attendu 2"
grep -q 'No workflow file or directory given' <<<"$out" || fail "pas de refus « No workflow file or directory given »"

step "batch avec un workflow d'exemple de l'archive (« ${WORKFLOW##*/} »)"
tmp=$(docker create "$IMAGE"); docker cp -q "$tmp:/opt/knime/knime-workspace.zip" "$work/"; docker rm "$tmp" >/dev/null
mkdir -p "$work/files" "$work/run"
python3 - "$work/knime-workspace.zip" "$WORKFLOW" "$work/files/workflow.knwf" <<'EOF'
import sys, zipfile
src, prefix, dst = sys.argv[1], sys.argv[2].rstrip('/') + '/', sys.argv[3]
top = prefix.rstrip('/').split('/')[-1] + '/'
n = 0
with zipfile.ZipFile(src) as zin, zipfile.ZipFile(dst, 'w', zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        if item.filename.startswith(prefix) and not item.is_dir():
            zout.writestr(top + item.filename[len(prefix):], zin.read(item))
            n += 1
if n == 0:
    sys.exit('workflow introuvable : ' + prefix)
print(n, 'fichiers dans', dst)
EOF
cat > "$work/run/preferences.epf" <<'EOF'
file_export_version=3.0
/instance/org.eclipse.equinox.p2.ui.sdk.scheduler/enabled=false
EOF
chmod -R a+rX "$work/files" "$work/run"
set +e
out=$(docker run "${RESTRICT[@]}" "${POD[@]}" -v "$work/files:/workspace/files:ro" -v "$work/run:/opt/graal/run:ro" \
      "$IMAGE" timeout 600 "${BATCH[@]}" -reset -nosave -workflowFile=/workspace/files/workflow.knwf \
      -preferences=/opt/graal/run/preferences.epf -vmargs -Xmx1024m 2>&1); rc=$?
set -e
# Affichage seulement (`|| true` : sous pipefail, un grep sans ligne arrêtait le smoke SANS
# montrer l'erreur) ; le verdict est le code de sortie ci-dessous, qui affiche la fin du journal.
echo "$out" | grep -E 'Workflow executed sucessfully|Workflow executed successfully|ERROR|executed' | head -n 8 || true
echo "code de sortie : $rc"
[ "$rc" = 0 ] || { echo "$out" | tail -n 40; fail "workflow en échec (code $rc)"; }

printf '\nSMOKE OK : %s\n' "$IMAGE"
