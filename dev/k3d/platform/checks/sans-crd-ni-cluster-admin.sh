#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# graal s'installe SANS CRD et tourne SANS droit de cluster (registres F4.4 et F9.2, 2026-10-10).
#
#   dev/verrou.sh pile-a 10m -- dev/k3d/platform/checks/sans-crd-ni-cluster-admin.sh
#
# C1  les charts rendus en profil VANILLA (values-vanilla.example.yaml : Ingress standard, base
#     externe, Secrets fournis) — et en surcouche OpenShift — ne contiennent AUCUN objet
#     cluster-scoped (comparé à `kubectl api-resources --namespaced=false` du cluster, pas à une
#     liste écrite à la main) ni AUCUNE instance de CRD (comparée aux CRD installées sur le cluster
#     ET à la liste des groupes d'API natifs). Témoin : le profil de l'exploitant (values-dev.yaml ; à
#     défaut, vanilla en `ingress.kind=virtualserver`), lui, DOIT être vu comme consommateur de
#     CRD (VirtualServer) — sinon le contrôle ne voit rien.
# C2  le ServiceAccount de graal-api n'a AUCUN droit de cluster : `kubectl auth can-i --as=…` sur
#     nodes, namespaces, clusterroles, CRD, Secrets d'autres namespaces, pods/exec — tous « no » ;
#     et ses droits UTILES (Jobs, ConfigMaps, NetworkPolicy dans graal-run) « yes » : un compte qui
#     ne peut rien du tout passerait aussi C2 pour de mauvaises raisons.
# C3  aucun ClusterRoleBinding ni RoleBinding hors graal-run ne vise ce ServiceAccount.
#
# Lecture seule : rien n'est créé ni modifié sur le cluster. Contexte k3d-graal seul.
set -euo pipefail
# shellcheck source=../../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../../lib/common.sh"
verrou_attendu pile-a
need kubectl helm python3

K3D_CONTEXT="${K3D_CONTEXT:-k3d-graal}"
CHARTS="$REPO_ROOT/deploy"
SA="system:serviceaccount:graal:graal-api"
kx() { kubectl --context "$K3D_CONTEXT" "$@"; }
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT

VERTS=0 ROUGES=0
verdict() {
  if [ "$1" = 0 ]; then VERTS=$((VERTS + 1)); printf '%s\n' "${C_GREEN}✔${C_OFF} $2"
  else ROUGES=$((ROUGES + 1)); printf '%s\n' "${C_RED}✘${C_OFF} $2"; fi
}

# Faux tag/digest, comme deploy/check-charts.sh : le rendu exige les deux (ADR 0004, 0030).
F=0000000000000000000000000000000000000000
D=sha256:0000000000000000000000000000000000000000000000000000000000000000
SETS=()
for c in api lowcode console site mcp mlflow; do SETS+=(--set-string "$c.image.tag=$F" --set-string "$c.image.digest=$D"); done

# ── Ce que le cluster dit être cluster-scoped, et ce que ses CRD définissent ─────────────────────
kx api-resources --namespaced=false --no-headers -o wide 2>/dev/null \
  | awk '{for (i=1;i<=NF;i++) if ($i=="false") {print $(i+1); break}}' | sort -u > "$TMP/cluster-kinds"
kx get crd -o jsonpath='{range .items[*]}{.spec.group}/{.spec.names.kind}{"\n"}{end}' | sort -u > "$TMP/crd-kinds"
log "$(wc -l < "$TMP/cluster-kinds") kinds cluster-scoped, $(wc -l < "$TMP/crd-kinds") kinds définis par des CRD sur $K3D_CONTEXT"

analyse() { # <nom> <fichier rendu> → « objets ; cluster-scoped ; CRD » (listes)
  python3 - "$1" "$2" "$TMP/cluster-kinds" "$TMP/crd-kinds" <<'PY'
import sys, yaml
nom, rendu, ck, crd = sys.argv[1:5]
cluster = set(open(ck).read().split())
crds = set(open(crd).read().split())
# Groupes NATIFS de Kubernetes : tout autre groupe vient d'une CRD (ou d'un APIService agrégé).
natifs = {"", "apps", "batch", "policy", "autoscaling", "networking.k8s.io", "rbac.authorization.k8s.io",
          "storage.k8s.io", "scheduling.k8s.io", "coordination.k8s.io", "discovery.k8s.io",
          "node.k8s.io", "admissionregistration.k8s.io", "apiextensions.k8s.io",
          "certificates.k8s.io", "events.k8s.io", "flowcontrol.apiserver.k8s.io", "resource.k8s.io"}
objets, hors_ns, cr = [], [], []
for d in yaml.safe_load_all(open(rendu)):
    if not isinstance(d, dict) or "kind" not in d:
        continue
    kind = d["kind"]; av = d.get("apiVersion", "")
    groupe = av.split("/")[0] if "/" in av else ""
    n = f"{kind}/{d.get('metadata', {}).get('name')}"
    objets.append(n)
    if kind in cluster or kind == "CustomResourceDefinition":
        hors_ns.append(n)
    if f"{groupe}/{kind}" in crds or groupe not in natifs:
        cr.append(f"{n} ({av})")
print(f"{len(objets)}|{','.join(hors_ns)}|{','.join(cr)}")
PY
}
rendre() { # <fichier> <args helm…>
  local out=$1; shift
  { helm template graal "$CHARTS/graal" --namespace graal "$@" "${SETS[@]}"; echo '---'
    helm template graal-keycloak "$CHARTS/keycloak" --namespace graal "${KC_ARGS[@]}"; } > "$out"
}

# ── C1 ──────────────────────────────────────────────────────────────────────────────────────────
KC_ARGS=(-f "$CHARTS/keycloak/values-vanilla.example.yaml")
rendre "$TMP/vanilla.yaml" -f "$CHARTS/graal/values-vanilla.example.yaml"
IFS='|' read -r n hors cr <<<"$(analyse vanilla "$TMP/vanilla.yaml")"
verdict "$([ -z "$hors" ] && [ -z "$cr" ] && echo 0 || echo 1)" \
  "C1 profil vanilla : $n objets, cluster-scoped : ${hors:-aucun}, instances de CRD : ${cr:-aucune}"
python3 -c 'import sys,yaml; print("    kinds :", ", ".join(sorted({d["kind"] for d in yaml.safe_load_all(open(sys.argv[1])) if isinstance(d,dict) and "kind" in d})))' "$TMP/vanilla.yaml"

KC_ARGS=(-f "$CHARTS/keycloak/values-vanilla.example.yaml" -f "$CHARTS/keycloak/values-openshift.example.yaml")
rendre "$TMP/openshift.yaml" -f "$CHARTS/graal/values-vanilla.example.yaml" -f "$CHARTS/graal/values-openshift.example.yaml"
IFS='|' read -r n hors cr <<<"$(analyse openshift "$TMP/openshift.yaml")"
verdict "$([ -z "$hors" ] && [ -z "$cr" ] && echo 0 || echo 1)" \
  "C1 profil vanilla + OpenShift : $n objets, cluster-scoped : ${hors:-aucun}, instances de CRD : ${cr:-aucune}"

# Témoin : un profil qui consomme des CRD (VirtualServer) ; le contrôle doit les voir. Celui de
# l'exploitant (values-dev.yaml) s'il est là, sinon vanilla passé en VirtualServer.
EXP="$EXPLOITANT_DIR/deploy"  # dépôt de déploiement de l'exploitant (dev/lib/common.sh)
if [ -f "$EXP/graal/values-dev.yaml" ] && [ -f "$EXP/keycloak/values-dev.yaml" ]; then
  KC_ARGS=(-f "$EXP/keycloak/values-dev.yaml")
  rendre "$TMP/dev.yaml" -f "$EXP/graal/values-dev.yaml"
  temoin="exploitant (values-dev)"
else
  KC_ARGS=(-f "$CHARTS/keycloak/values-vanilla.example.yaml" --set ingress.kind=virtualserver)
  rendre "$TMP/dev.yaml" -f "$CHARTS/graal/values-vanilla.example.yaml" --set ingress.kind=virtualserver
  temoin="vanilla en VirtualServer"
fi
IFS='|' read -r n hors cr <<<"$(analyse dev "$TMP/dev.yaml")"
verdict "$([ -z "$hors" ] && [ -n "$cr" ] && echo 0 || echo 1)" \
  "C1 témoin $temoin : CRD VUES comme attendu (${cr:0:160}…), cluster-scoped : ${hors:-aucun}"

# ── C2 ──────────────────────────────────────────────────────────────────────────────────────────
peut() { kx auth can-i "$@" --as="$SA" 2>/dev/null || true; }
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
oui=(
  "create jobs.batch -n graal-run"
  "create configmaps -n graal-run"
  "create networkpolicies.networking.k8s.io -n graal-run"
  "get secrets -n graal-run"
)
refus=0 trous=()
for q in "${non[@]}"; do
  # shellcheck disable=SC2086
  r="$(peut $q)"
  printf '    can-i %-55s → %s\n' "$q" "$r"
  [ "$r" = no ] && refus=$((refus + 1)) || trous+=("$q")
done
verdict "$([ ${#trous[@]} -eq 0 ] && echo 0 || echo 1)" "C2 $SA : $refus/${#non[@]} droits de cluster ou hors périmètre REFUSÉS${trous:+ — ACCORDÉS À TORT : ${trous[*]}}"
accordes=0 manques=()
for q in "${oui[@]}"; do
  # shellcheck disable=SC2086
  r="$(peut $q)"
  printf '    can-i %-55s → %s\n' "$q" "$r"
  [ "$r" = yes ] && accordes=$((accordes + 1)) || manques+=("$q")
done
verdict "$([ ${#manques[@]} -eq 0 ] && echo 0 || echo 1)" "C2 témoin : ses $accordes/${#oui[@]} droits UTILES dans graal-run sont accordés${manques:+ — MANQUENT : ${manques[*]}}"

# ── C3 ──────────────────────────────────────────────────────────────────────────────────────────
kx get clusterrolebindings -o json > "$TMP/crb.json"
kx get rolebindings -A -o json > "$TMP/rb.json"
liaisons="$(python3 - "$TMP/crb.json" "$TMP/rb.json" <<'PY'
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
hors_run="$(tr ' ' '\n' <<<"$liaisons" | grep -v '^RoleBinding/graal-run/' | grep . || true)"
verdict "$([ -z "$hors_run" ] && echo 0 || echo 1)" "C3 liaisons visant graal/graal-api : ${liaisons:-aucune}${hors_run:+ — HORS graal-run : $hors_run}"

printf '\n%s verts, %s rouges\n' "$VERTS" "$ROUGES"
[ "$ROUGES" -eq 0 ]
