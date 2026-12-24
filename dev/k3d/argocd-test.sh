#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# dev/k3d/argocd-test.sh: DEPLOY graal THROUGH ARGOCD, from git, on the k3d cluster.
#
#   dev/k3d/argocd-test.sh                                    # installs ArgoCD, serves the two repositories,
#                                                             # creates the project + the Applications
#   dev/k3d/argocd-test.sh --down                             # removes everything this script set up
#
# The operator's deployment repository (GRAAL_OPERATOR_DIR, dev/lib/common.sh) carries the enrollment
# files (`<folder>/*.yaml`, one per Application, `app:` key: path, targetRevision,
# helm.valuesFile, helm.releaseName) and the values. As on the platform, each Application has TWO
# sources: the chart (this repository) and the values (`ref: values`, the operator's repository, at its current
# commit). GRAAL_ARGOCD_APPS_DIR names the enrollment folder (MANDATORY; it must be INSIDE the
# operator's repository).
#
# ┌─ WHY THIS SCRIPT EXISTS ──────────────────────────────────────────────────────────────────────┐
# │ `dev/k3d/platform/up.sh` deploys the three charts with `helm upgrade --install`. It is        │
# │ useful and it is NOT what will happen on `dev`: there, an ApplicationSet reads the            │
# │ enrollment files, and ArgoCD renders and applies, under an AppProject that                    │
# │ FORBIDS object types. Two things a `helm upgrade` never puts to the test:                     │
# │   · does the chart render with `values-dev.yaml` ALONE, as ArgoCD will call it;               │
# │   · does the AppProject let through everything the charts render (`clusterResourceWhitelist:` │
# │     [] and the `namespaceResourceBlacklist` refuse at SYNC, not at render).                   │
# │                                                                                               │
# │ This script puts them to the test, on a disposable cluster, with the platform's REAL          │
# │ ArgoCD version and a COPY of the real AppProject: only the destination (in-cluster) and       │
# │ the `sourceRepo` (a local `git daemon`) change.                                               │
# └───────────────────────────────────────────────────────────────────────────────────────────────┘
#
# ⚠️ IT REPLACES THE HELM RELEASES. `--down` does not put them back: go through
#    `dev/k3d/platform/up.sh` again to return to the documented state of the local loop.
#
# ⚠️ AND IT INVALIDATES `dev/k3d/graal-api.kubeconfig`. The `helm uninstall` deletes the
#    `graal-api` ServiceAccount, which ArgoCD recreates with ANOTHER uid: the kubeconfig token
#    no longer authenticates anything, and the I8 and P7 checks of the smoke fail on
#    "pod creation refused (graal-api token expired?)". This script regenerates it at the end.
set -uo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$HERE/../.." && pwd)"
# shellcheck source=../lib/common.sh
. "$REPO_ROOT/dev/lib/common.sh"
CTX="k3d-graal"
NS=graal
ARGO_NS=argocd
# The ArgoCD version of the target platform (to be aligned with theirs).
ARGO_VERSION="${ARGO_VERSION:-v3.2.0}"
APPS_DIR="${GRAAL_ARGOCD_APPS_DIR:?GRAAL_ARGOCD_APPS_DIR: the folder of the enrollment files, in the operator repository}"
GITD=graal-gitd
SA_KUBECONFIG="$REPO_ROOT/dev/k3d/graal-api.kubeconfig"

k() { kubectl --context "$CTX" "$@"; }
log() { printf '[argocd-test.sh] %s\n' "$*"; }
ok() { printf '\033[32m✔\033[0m %s\n' "$*"; }
die() { printf '\033[31m✘ %s\033[0m\n' "$*" >&2; exit 1; }

down() {
  log "removing the Applications (with their finalizer: ArgoCD deletes the objects it owns)…"
  # ALL the Applications of the namespace (it belongs to this script), not a hand-written
  # list: the operator's enrollment has had 4 since demo-source, and the 4th, left with its
  # finalizer once the controller was gone, blocked the deletion of the namespace (read on 2026-12-08:
  # namespace "Terminating", ArgoCD reinstallation refused on the next pass).
  k -n "$ARGO_NS" delete applications.argoproj.io --all \
     --ignore-not-found --wait=true --timeout=5m >/dev/null 2>&1
  # An Application left there (controller already stopped): finalizer removed, otherwise the namespace does not go.
  for a in $(k -n "$ARGO_NS" get applications.argoproj.io -o name 2>/dev/null); do
    k -n "$ARGO_NS" patch "$a" --type merge -p '{"metadata":{"finalizers":null}}' >/dev/null 2>&1
  done
  k -n "$ARGO_NS" delete appproject tenant-graal --ignore-not-found >/dev/null 2>&1
  k delete ns "$ARGO_NS" --ignore-not-found --wait=false >/dev/null 2>&1
  docker rm -f "$GITD" >/dev/null 2>&1
  ok "removed. To return to the documented local loop: dev/k3d/platform/up.sh"
}

[ "${1:-}" = "--down" ] && { down; exit 0; }

k cluster-info >/dev/null 2>&1 || die "cluster $CTX unreachable (→ dev/k3d/up.sh)"
[ -n "$APPS_DIR" ] && [ -d "$APPS_DIR" ] \
  || die "operator enrollment missing ($APPS_DIR): GRAAL_OPERATOR_DIR or GRAAL_ARGOCD_APPS_DIR"
git -C "$OPERATOR_DIR" rev-parse HEAD >/dev/null 2>&1 \
  || die "$OPERATOR_DIR is not a git repository (the daemon serves it as the second source, ref: values)"

# ── 1. ArgoCD, the platform version ──────────────────────────────────────────────────────────
if ! k -n "$ARGO_NS" get deploy argocd-repo-server >/dev/null 2>&1; then
  log "installing ArgoCD $ARGO_VERSION in $ARGO_NS…"
  k create ns "$ARGO_NS" --dry-run=client -o yaml | k apply -f - >/dev/null
  k -n "$ARGO_NS" apply -f \
    "https://raw.githubusercontent.com/argoproj/argo-cd/$ARGO_VERSION/manifests/install.yaml" >/dev/null \
    || die "cannot install ArgoCD (network?)"
fi
for d in argocd-repo-server argocd-server; do
  k -n "$ARGO_NS" rollout status "deploy/$d" --timeout=10m >/dev/null || die "$d is not ready"
done
k -n "$ARGO_NS" rollout status statefulset/argocd-application-controller --timeout=10m >/dev/null 2>&1
ok "ArgoCD $ARGO_VERSION ready"

# ── 2. The repository, served on the cluster network ─────────────────────────────────────────
# `git daemon` rather than the real GitHub: the repository is private, ArgoCD would need
# credentials, and above all we want to test the WORK IN PROGRESS, not what is pushed.
# `safe.directory`: without it, git refuses a repository whose uid differs ("dubious ownership")
# and the daemon answers "Could not read from remote repository", without saying why.
# A daemon from before the repository split (without /srv/operator) is recreated.
if docker inspect "$GITD" >/dev/null 2>&1 \
   && ! docker inspect -f '{{range .Mounts}}{{.Destination}} {{end}}' "$GITD" | grep -q /srv/operator; then
  docker rm -f "$GITD" >/dev/null 2>&1
fi
if ! docker inspect "$GITD" >/dev/null 2>&1; then
  log "git daemon on the k3d-graal network (read-only repositories)…"
  docker run -d --name "$GITD" --network k3d-graal --entrypoint sh \
    -v "$REPO_ROOT:/srv/graal:ro" -v "$OPERATOR_DIR:/srv/operator:ro" alpine:3.21 \
    -c 'apk add --no-cache git git-daemon >/dev/null \
        && git config --global --add safe.directory "*" \
        && git daemon --export-all --base-path=/srv --reuseaddr --listen=0.0.0.0 --port=9418 /srv' \
    >/dev/null || die "git daemon impossible"
fi
for _ in $(seq 1 30); do
  docker run --rm --network k3d-graal --entrypoint sh alpine/git:latest \
    -c "git ls-remote git://$GITD/graal >/dev/null 2>&1" && break
  sleep 2
done
REV="$(git -C "$REPO_ROOT" rev-parse HEAD)"
BRANCH="$(git -C "$REPO_ROOT" branch --show-current)"
ok "repository served at git://$GITD/graal (branch $BRANCH, ${REV:0:8})"

# ── 3. The AppProject: COPY of the platform's (`graal` tenant) ──────────────────────────────
# Only `destinations[].server` (in-cluster) and `sourceRepos` (the daemon) change. The
# restrictions are identical: that is the whole point.
k apply -f - >/dev/null <<YAML || die "AppProject refused"
apiVersion: argoproj.io/v1alpha1
kind: AppProject
metadata: {name: tenant-graal, namespace: $ARGO_NS}
spec:
  description: "graal — k3d COPY of the restrictions of the platform AppProject"
  sourceRepos: ['git://$GITD/graal', 'git://$GITD/operator']
  destinations:
    - {server: "https://kubernetes.default.svc", namespace: $NS}
    - {server: "https://kubernetes.default.svc", namespace: graal-run}
  clusterResourceWhitelist: []
  namespaceResourceBlacklist:
    - {group: "", kind: ResourceQuota}
    - {group: "", kind: LimitRange}
    - {group: networking.k8s.io, kind: NetworkPolicy}
    - {group: rbac.authorization.k8s.io, kind: Role}
    - {group: rbac.authorization.k8s.io, kind: RoleBinding}
  orphanedResources:
    warn: true
    ignore:
      - {group: "", kind: ResourceQuota}
      - {group: "", kind: LimitRange}
      - {group: networking.k8s.io, kind: NetworkPolicy}
      - {group: "", kind: Secret}
      - {group: "", kind: PersistentVolumeClaim}
YAML
ok "AppProject tenant-graal (same restrictions as the platform)"

# ── 4. The Helm releases give way ────────────────────────────────────────────────────────────
for r in graal graal-keycloak graal-postgres; do
  helm --kube-context "$CTX" -n "$NS" status "$r" >/dev/null 2>&1 || continue
  log "helm uninstall $r (ArgoCD will redeploy it from git)…"
  helm --kube-context "$CTX" -n "$NS" uninstall "$r" --wait --timeout 5m >/dev/null 2>&1
done

# ── 5. The Applications, DERIVED FROM THE REAL ENROLLMENT FILES ──────────────────────────────
# They are not rewritten by hand: we read `$APPS_DIR/*.yaml`, those the platform's ApplicationSet
# will read. A gap between this test and reality would be a test that tests nothing.
# Only addition: the LOCAL k3d values file, second (imported images, no Harbor).
python3 - "$APPS_DIR" "$GITD" "$ARGO_NS" "$NS" > /tmp/argocd-test-apps.yaml <<'PY' || die "cannot generate the Applications"
import sys, glob, yaml, os
apps_dir, gitd, argo_ns, ns = sys.argv[1:5]
locaux = {"deploy/graal": "graal-local.yaml", "deploy/keycloak": "keycloak-local.yaml",
          "deploy/postgres": "postgres-local.yaml"}
for f in sorted(glob.glob(os.path.join(apps_dir, "*.yaml"))):
    app = (yaml.safe_load(open(f)) or {}).get("app")
    if not app:
        continue
    vf = ["$values/" + app["helm"]["valuesFile"], "../../dev/k3d/platform/values/" + locaux[app["path"]]]
    print(f"""---
apiVersion: argoproj.io/v1alpha1
kind: Application
metadata:
  name: graal-{app['name']}-dev
  namespace: {argo_ns}
  finalizers: [resources-finalizer.argocd.argoproj.io]
spec:
  project: tenant-graal
  sources:
    - repoURL: git://{gitd}/graal
      path: {app['path']}
      targetRevision: {app['targetRevision']}
      helm:
        releaseName: {app['helm']['releaseName']}
        valueFiles: {vf}
    - repoURL: git://{gitd}/operator
      targetRevision: HEAD
      ref: values
  destination: {{server: https://kubernetes.default.svc, namespace: {ns}}}
  syncPolicy:
    automated: {{prune: true, selfHeal: true}}
    retry: {{limit: 5, backoff: {{duration: 30s}}}}""")
PY
k apply -f /tmp/argocd-test-apps.yaml >/dev/null 2>&1 || die "Applications refused"
ok "$(grep -c '^kind: Application$' /tmp/argocd-test-apps.yaml) Applications created from $APPS_DIR (targetRevision read from the files)"

# ── 6. We wait for convergence, and we SAY it ────────────────────────────────────────────────
log "waiting for Synced/Healthy on all (≤ 15 min)…"
# ⚠️ WE REQUIRE THE POSITIVE STATE, the mere absence of a negative state is not enough.
# Written at first as `case *OutOfSync*|*Progressing*) wait ;; *) all good ;;`, this
# wait turned GREEN on three Applications whose `status` did not exist yet:
# the jsonpath output "graal-app-dev=/ … ", which matches no negative pattern, so the
# `*)` concluded "converged". A verdict drawn from the absence of a signal is not a verdict.
# So we count the Applications, and require EACH to be exactly `Synced/Healthy`.
expected_value="$(k -n "$ARGO_NS" get applications -o name 2>/dev/null | wc -l | tr -d ' ')"
[ "${expected_value:-0}" -ge 3 ] || die "fewer than 3 Applications present ($expected_value) — nothing to wait for"
finished=0
for i in $(seq 1 90); do
  good="$(k -n "$ARGO_NS" get applications \
            -o jsonpath='{range .items[*]}{.status.sync.status}/{.status.health.status}{"\n"}{end}' 2>/dev/null \
          | grep -cx 'Synced/Healthy')"
  [ "${good:-0}" -eq "$expected_value" ] && { finished=1; break; }
  sleep 10
done
k -n "$ARGO_NS" get applications \
  -o custom-columns='APPLICATION:.metadata.name,SYNC:.status.sync.status,HEALTH:.status.health.status,PHASE:.status.operationState.phase,REVISION:.status.sync.revision'
[ "$finished" = "1" ] || die "$good/$expected_value Application(s) Synced/Healthy after 15 min — kubectl -n $ARGO_NS describe app <name>"
ok "$expected_value/$expected_value Applications Synced/Healthy on ${REV:0:8}"

# ── 7. The SA token, which the uninstall invalidated ─────────────────────────────────────────
# ⚠️ THROUGH THE HELPER, NOT THROUGH A LOCAL COPY. This script had its own `cat > $SA_KUBECONFIG`,
# and it wrote it in FLOW style (`cluster: {server: …}`): exactly the defect that
# `write_sa_kubeconfig_lib()` of `dev/lib/common.sh` documents and avoids. Consequence measured on
# 2026-09-27, after an ArgoCD deployment that was nonetheless 3/3 Synced/Healthy: `dev/smoke/smoke.sh`
# rewrites the server address with a `sed "s|^\( *server: \).*|…|"` before storing the
# kubeconfig in the infrastructure; in flow style NO line starts with `server: `, the sed
# does not match, the infrastructure leaves with the HOST address (`127.0.0.1:6550`) and the graal-api
# container dials itself. R1 of the smoke then returns **500 UNKNOWN** after 80 s.
#
# The underlying fix is not to rewrite the block in block style here: it is to no longer have
# two writers. A defect fixed in a helper and left in its copy always comes back.
if write_sa_kubeconfig_lib "$CTX" "$SA_KUBECONFIG"; then
  ok "graal-api SA kubeconfig regenerated (otherwise I8 and P7 of the smoke fail)"
else
  warn "SA kubeconfig not regenerated: I8 and P7 of the smoke will fail — dev/k3d/up.sh sets it again"
fi

printf '\n'
log "next: dev/smoke/smoke.sh --k3d      (15 checks expected green)"
log "back to the local loop: dev/k3d/argocd-test.sh --down then dev/k3d/platform/up.sh"
