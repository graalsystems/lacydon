#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke for runtime-images/knime, under a simulated PSA restricted constraint (--cap-drop=ALL,
# no-new-privileges, WITHOUT --user), readOnlyRootFilesystem (--read-only, executable /tmp, HOME and
# /workspace as tmpfs like the emptyDir volumes) and network cut off (--network none --hostname localhost).
#   1. identity, tini as PID 1, curl, read-only installation;
#   2. batch WITHOUT a workflow: the batch application starts (OSGi, configuration area in HOME)
#      and refuses cleanly (code 2, "No workflow file or directory given") — no crash of the
#      launcher and no GUI;
#   3. batch WITH a real workflow: an example shipped in the KNIME archive (knime-workspace.zip,
#      "Basic Examples/CountIf and SumIf"), packaged as .knwf and run with the command of record
#      §3.14 (-reset -nosave -workflowFile=… -preferences=… -vmargs -Xmx…); code 0 expected.
# Usage: runtime-images/knime/smoke.sh [image]   (default graal-rt-test/knime:5.8.4)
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
fail() { echo "FAILED: $*" >&2; exit 1; }

step "default identity (without --user)"
ids=$(docker run "${RESTRICT[@]}" "$IMAGE" sh -c 'echo "$(id -u):$(id -g)"')
[ "$ids" = "10001:10001" ] || fail "uid:gid = $ids"
echo "uid:gid = $ids"

step "tini as PID 1, curl, installation read-only for 10001"
pid1=$(docker run "${RESTRICT[@]}" "$IMAGE" cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1"
docker run "${RESTRICT[@]}" "$IMAGE" curl --version | head -1
docker run "${RESTRICT[@]}" "$IMAGE" sh -c '! touch /opt/knime/x 2>/dev/null && ! touch /opt/knime/configuration/x 2>/dev/null \
    && grep -x -- "--launcher.appendVmargs" /opt/knime/knime.ini && ls /opt/knime/plugins | grep -m1 "org.knime.binary.jre"'

step "batch without a workflow: starts and refuses cleanly"
set +e
# The options of record §3.14 WITHOUT -workflowFile. With NO option at all, the BatchExecutor of
# KNIME 5.8 prints the usage and exits with 0 (measured on 2026-09-28): that is not a refusal. With
# options but no workflow, it must exit with 2 ("parameters are wrong or missing").
out=$(docker run "${RESTRICT[@]}" "${POD[@]}" "$IMAGE" timeout 300 "${BATCH[@]}" -reset -nosave 2>&1); rc=$?
set -e
echo "$out" | grep -v -E '^\s*$' | grep -v -E '^(--add-|-D|-X)' | tail -n 3
echo "exit code: $rc"
[ "$rc" = 2 ] || fail "code $rc without a workflow, expected 2"
grep -q 'No workflow file or directory given' <<<"$out" || fail "no 'No workflow file or directory given' refusal"

step "batch with an example workflow from the archive ('${WORKFLOW##*/}')"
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
    sys.exit('workflow not found: ' + prefix)
print(n, 'files in', dst)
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
# Display only (`|| true`: under pipefail, a grep matching no line stopped the smoke WITHOUT
# showing the error); the verdict is the exit code below, which prints the end of the log.
echo "$out" | grep -E 'Workflow executed sucessfully|Workflow executed successfully|ERROR|executed' | head -n 8 || true
echo "exit code: $rc"
[ "$rc" = 0 ] || { echo "$out" | tail -n 40; fail "workflow failed (code $rc)"; }

printf '\nSMOKE OK : %s\n' "$IMAGE"
