#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# graal installs WITHOUT CRDs and runs WITHOUT cluster permissions (registers F4.4 and F9.2, 2026-10-10).
#
#   dev/lock.sh stack-a 10m -- dev/k3d/platform/checks/no-crd-no-cluster-admin.sh
#
# C1  the charts rendered with the VANILLA profile (values-vanilla.example.yaml: standard Ingress,
#     external database, provided Secrets) — and with the OpenShift overlay — contain NO
#     cluster-scoped object (compared with the cluster's `kubectl api-resources --namespaced=false`,
#     not with a hand-written list) and NO CRD instance (compared with the CRDs installed on the
#     cluster AND with the list of native API groups). Control: the operator's profile
#     (values-dev.yaml; failing that, vanilla with `ingress.kind=virtualserver`) MUST be seen as a
#     CRD consumer (VirtualServer) — otherwise the check sees nothing.
# C2  the graal-api ServiceAccount has NO cluster permission: `kubectl auth can-i --as=…` on
#     nodes, namespaces, clusterroles, CRDs, Secrets of other namespaces, pods/exec — all "no";
#     and its USEFUL permissions (Jobs, ConfigMaps, NetworkPolicy in graal-run) "yes": an account
#     that can do nothing at all would also pass C2 for the wrong reasons.
# C3  no ClusterRoleBinding, and no RoleBinding outside graal-run, targets this ServiceAccount.
#
# Read-only: nothing is created or modified on the cluster. k3d-graal context only.
set -euo pipefail
# shellcheck source=../../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../../lib/common.sh"
wait_for_lock stack-a
need kubectl helm python3

K3D_CONTEXT="${K3D_CONTEXT:-k3d-graal}"
CHARTS="$REPO_ROOT/deploy"
SA="system:serviceaccount:graal:graal-api"
kx() { kubectl --context "$K3D_CONTEXT" "$@"; }
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT

PASSES=0 FAILURE_COUNT=0
verdict() {
  if [ "$1" = 0 ]; then PASSES=$((PASSES + 1)); printf '%s\n' "${C_GREEN}✔${C_OFF} $2"
  else FAILURE_COUNT=$((FAILURE_COUNT + 1)); printf '%s\n' "${C_RED}✘${C_OFF} $2"; fi
}

# Fake tag/digest, like deploy/check-charts.sh: the rendering requires both (ADR 0004, 0030).
F=0000000000000000000000000000000000000000
D=sha256:0000000000000000000000000000000000000000000000000000000000000000
SETS=()
for c in api lowcode console site mcp mlflow; do SETS+=(--set-string "$c.image.tag=$F" --set-string "$c.image.digest=$D"); done

# ── What the cluster says is cluster-scoped, and what its CRDs define ────────────────────────────
kx api-resources --namespaced=false --no-headers -o wide 2>/dev/null \
  | awk '{for (i=1;i<=NF;i++) if ($i=="false") {print $(i+1); break}}' | sort -u > "$TMP/cluster-kinds"
kx get crd -o jsonpath='{range .items[*]}{.spec.group}/{.spec.names.kind}{"\n"}{end}' | sort -u > "$TMP/crd-kinds"
log "$(wc -l < "$TMP/cluster-kinds") cluster-scoped kinds, $(wc -l < "$TMP/crd-kinds") kinds defined by CRDs on $K3D_CONTEXT"

analysis() { # <name> <rendered file> → "objects; cluster-scoped; CRD" (lists)
  python3 - "$1" "$2" "$TMP/cluster-kinds" "$TMP/crd-kinds" <<'PY'
import sys, yaml
item_name, rendered_output, ck, crd = sys.argv[1:5]
cluster = set(open(ck).read().split())
crds = set(open(crd).read().split())
# NATIVE Kubernetes groups: any other group comes from a CRD (or from an aggregated APIService).
native = {"", "apps", "batch", "policy", "autoscaling", "networking.k8s.io", "rbac.authorization.k8s.io",
          "storage.k8s.io", "scheduling.k8s.io", "coordination.k8s.io", "discovery.k8s.io",
          "node.k8s.io", "admissionregistration.k8s.io", "apiextensions.k8s.io",
          "certificates.k8s.io", "events.k8s.io", "flowcontrol.apiserver.k8s.io", "resource.k8s.io"}
objects, cluster_scoped, cr = [], [], []
for d in yaml.safe_load_all(open(rendered_output)):
    if not isinstance(d, dict) or "kind" not in d:
        continue
    kind = d["kind"]; av = d.get("apiVersion", "")
    group_obj = av.split("/")[0] if "/" in av else ""
    n = f"{kind}/{d.get('metadata', {}).get('name')}"
    objects.append(n)
    if kind in cluster or kind == "CustomResourceDefinition":
        cluster_scoped.append(n)
    if f"{group_obj}/{kind}" in crds or group_obj not in native:
        cr.append(f"{n} ({av})")
print(f"{len(objects)}|{','.join(cluster_scoped)}|{','.join(cr)}")
PY
}
render() { # <file> <helm args…>
  local out=$1; shift
  { helm template graal "$CHARTS/graal" --namespace graal "$@" "${SETS[@]}"; echo '---'
    helm template graal-keycloak "$CHARTS/keycloak" --namespace graal "${KC_ARGS[@]}"; } > "$out"
}

# ── C1 ──────────────────────────────────────────────────────────────────────────────────────────
KC_ARGS=(-f "$CHARTS/keycloak/values-vanilla.example.yaml")
render "$TMP/vanilla.yaml" -f "$CHARTS/graal/values-vanilla.example.yaml"
IFS='|' read -r n outside cr <<<"$(analysis vanilla "$TMP/vanilla.yaml")"
verdict "$([ -z "$outside" ] && [ -z "$cr" ] && echo 0 || echo 1)" \
  "C1 vanilla profile: $n objects, cluster-scoped: ${outside:-none}, CRD instances: ${cr:-none}"
python3 -c 'import sys,yaml; print("    kinds :", ", ".join(sorted({d["kind"] for d in yaml.safe_load_all(open(sys.argv[1])) if isinstance(d,dict) and "kind" in d})))' "$TMP/vanilla.yaml"

KC_ARGS=(-f "$CHARTS/keycloak/values-vanilla.example.yaml" -f "$CHARTS/keycloak/values-openshift.example.yaml")
render "$TMP/openshift.yaml" -f "$CHARTS/graal/values-vanilla.example.yaml" -f "$CHARTS/graal/values-openshift.example.yaml"
IFS='|' read -r n outside cr <<<"$(analysis openshift "$TMP/openshift.yaml")"
verdict "$([ -z "$outside" ] && [ -z "$cr" ] && echo 0 || echo 1)" \
  "C1 vanilla + OpenShift profile: $n objects, cluster-scoped: ${outside:-none}, CRD instances: ${cr:-none}"

# Control: a profile that consumes CRDs (VirtualServer); the check must see them. The operator's
# (values-dev.yaml) if it is there, otherwise vanilla switched to VirtualServer.
EXP="$OPERATOR_DIR/deploy"  # the operator's deployment repository (dev/lib/common.sh)
if [ -f "$EXP/graal/values-dev.yaml" ] && [ -f "$EXP/keycloak/values-dev.yaml" ]; then
  KC_ARGS=(-f "$EXP/keycloak/values-dev.yaml")
  render "$TMP/dev.yaml" -f "$EXP/graal/values-dev.yaml"
  control="operator (values-dev)"
else
  KC_ARGS=(-f "$CHARTS/keycloak/values-vanilla.example.yaml" --set ingress.kind=virtualserver)
  render "$TMP/dev.yaml" -f "$CHARTS/graal/values-vanilla.example.yaml" --set ingress.kind=virtualserver
  control="vanilla en VirtualServer"
fi
IFS='|' read -r n outside cr <<<"$(analysis dev "$TMP/dev.yaml")"
verdict "$([ -z "$outside" ] && [ -n "$cr" ] && echo 0 || echo 1)" \
  "C1 control $control: CRDs SEEN as expected (${cr:0:160}…), cluster-scoped: ${outside:-none}"

# ── C2 ──────────────────────────────────────────────────────────────────────────────────────────
can() { kx auth can-i "$@" --as="$SA" 2>/dev/null || true; }
non=(
  "list nodes"
  "get nodes"
  "create namespaces"
  "delete namespaces"
  "create clusterroles.rbac.authorization.k8s.io"
  "create clusterrolebindings.rbac.authorization.k8s.io"
  "create customresourcedefinitions.apiextensions.k8s.io"
  "list secrets -n kube-system"
  "get secrets -n default"
  "list secrets -n graal"
  "list secrets -n graal-run"
  "create roles.rbac.authorization.k8s.io -n graal-run"
  "create rolebindings.rbac.authorization.k8s.io -n graal-run"
  "create pods -n graal"
  "create pods/exec -n graal-run"
  "create deployments.apps -n graal"
  "create jobs.batch -n default"
  "impersonate serviceaccounts"
  "create persistentvolumes"
  "list pods -A"
)
yes=(
  "create jobs.batch -n graal-run"
  "create configmaps -n graal-run"
  "create networkpolicies.networking.k8s.io -n graal-run"
  "get secrets -n graal-run"
)
refusal=0 holes=()
for q in "${non[@]}"; do
  # shellcheck disable=SC2086
  r="$(can $q)"
  printf '    can-i %-55s → %s\n' "$q" "$r"
  [ "$r" = no ] && refusal=$((refusal + 1)) || holes+=("$q")
done
verdict "$([ ${#holes[@]} -eq 0 ] && echo 0 || echo 1)" "C2 $SA: $refusal/${#non[@]} cluster or out-of-scope permissions REFUSED${holes:+ — WRONGLY GRANTED: ${holes[*]}}"
granted=0 gaps=()
for q in "${yes[@]}"; do
  # shellcheck disable=SC2086
  r="$(can $q)"
  printf '    can-i %-55s → %s\n' "$q" "$r"
  [ "$r" = yes ] && granted=$((granted + 1)) || gaps+=("$q")
done
verdict "$([ ${#gaps[@]} -eq 0 ] && echo 0 || echo 1)" "C2 control: $granted/${#yes[@]} of its USEFUL permissions in graal-run are granted${gaps:+ — MISSING: ${gaps[*]}}"

# ── C3 ──────────────────────────────────────────────────────────────────────────────────────────
kx get clusterrolebindings -o json > "$TMP/crb.json"
kx get rolebindings -A -o json > "$TMP/rb.json"
bindings="$(python3 - "$TMP/crb.json" "$TMP/rb.json" <<'PY'
import sys, json
out = []
for f in sys.argv[1:]:
    for b in json.load(open(f)).get("items", []):
        for sub in b.get("subjects") or []:
            if sub.get("kind") == "ServiceAccount" and sub.get("name") == "graal-api" and sub.get("namespace") == "graal":
                m, r = b["metadata"], b["roleRef"]
                out.append(f"{b['kind']}/{m.get('namespace', '-')}/{m['name']}->{r['kind']}/{r['name']}")
print(" ".join(out))
PY
)"
outside_run="$(tr ' ' '\n' <<<"$bindings" | grep -v '^RoleBinding/graal-run/' | grep . || true)"
verdict "$([ -z "$outside_run" ] && echo 0 || echo 1)" "C3 bindings targeting graal/graal-api: ${bindings:-none}${outside_run:+ — OUTSIDE graal-run: $outside_run}"

printf '\n%s green, %s red\n' "$PASSES" "$FAILURE_COUNT"
[ "$FAILURE_COUNT" -eq 0 ]
