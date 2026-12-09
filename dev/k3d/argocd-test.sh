#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# dev/k3d/argocd-test.sh — DÉPLOYER graal PAR ARGOCD, depuis git, sur le cluster k3d.
#
#   dev/k3d/argocd-test.sh                                    # installe ArgoCD, sert les deux dépôts,
#                                                             # crée le projet + les Applications
#   dev/k3d/argocd-test.sh --down                             # retire tout ce que ce script a posé
#
# Le dépôt de déploiement de l'exploitant (GRAAL_EXPLOITANT_DIR, dev/lib/common.sh) porte les fichiers
# d'enrôlement (`<dossier>/*.yaml`, un par Application, clé `app:` — path, targetRevision,
# helm.valuesFile, helm.releaseName) et les values. Comme sur la plateforme, chaque Application a DEUX
# sources : le chart (ce dépôt) et les values (`ref: values`, le dépôt de l'exploitant, à son commit
# courant). GRAAL_ARGOCD_APPS_DIR nomme le dossier d'enrôlement (OBLIGATOIRE ; il doit être DANS le dépôt
# de l'exploitant).
#
# ┌─ POURQUOI CE SCRIPT EXISTE ────────────────────────────────────────────────────────────────┐
# │ `dev/k3d/platform/up.sh` déploie les trois charts par `helm upgrade --install`. C'est utile │
# │ et ce n'est PAS ce qui se passera sur `dev` : là-bas, un ApplicationSet lit les fichiers    │
# │ d'enrôlement, et c'est ArgoCD qui rend et applique, sous un AppProject qui                  │
# │ INTERDIT des types d'objets. Deux choses qu'un `helm upgrade` ne met jamais à l'épreuve :    │
# │   · le chart se rend-il avec `values-dev.yaml` SEUL, tel qu'ArgoCD l'appellera ;            │
# │   · l'AppProject laisse-t-il passer tout ce que les charts rendent (`clusterResourceWhitelist:` │
# │     [] et le `namespaceResourceBlacklist` refusent au SYNC, pas au rendu).                   │
# │                                                                                              │
# │ Ce script les met à l'épreuve, sur un cluster jetable, avec la VRAIE version d'ArgoCD de la  │
# │ plateforme et une COPIE du vrai AppProject — seuls la destination (in-cluster) et le         │
# │ `sourceRepo` (un `git daemon` local) changent.                                               │
# └──────────────────────────────────────────────────────────────────────────────────────────────┘
#
# ⚠️ IL REMPLACE LES RELEASES HELM. `--down` ne les remet pas : repasser par
#    `dev/k3d/platform/up.sh` pour revenir à l'état documenté de la boucle locale.
#
# ⚠️ ET IL INVALIDE `dev/k3d/graal-api.kubeconfig`. Le `helm uninstall` supprime le
#    ServiceAccount `graal-api`, qu'ArgoCD recrée avec un AUTRE uid : le jeton du kubeconfig
#    n'authentifie plus rien, et les contrôles I8 et P7 du smoke tombent sur
#    « création du pod refusée (jeton graal-api expiré ?) ». Ce script le régénère à la fin.
set -uo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$HERE/../.." && pwd)"
# shellcheck source=../lib/common.sh
. "$REPO_ROOT/dev/lib/common.sh"
CTX="k3d-graal"
NS=graal
ARGO_NS=argocd
# La version d'ArgoCD de la plateforme cible (à aligner sur la sienne).
ARGO_VERSION="${ARGO_VERSION:-v3.2.0}"
APPS_DIR="${GRAAL_ARGOCD_APPS_DIR:?GRAAL_ARGOCD_APPS_DIR : le dossier des fichiers d enrolement, dans le depot de l exploitant}"
GITD=graal-gitd
SA_KUBECONFIG="$REPO_ROOT/dev/k3d/graal-api.kubeconfig"

k() { kubectl --context "$CTX" "$@"; }
log() { printf '[argocd-test.sh] %s\n' "$*"; }
ok() { printf '\033[32m✔\033[0m %s\n' "$*"; }
die() { printf '\033[31m✘ %s\033[0m\n' "$*" >&2; exit 1; }

down() {
  log "retrait des Applications (avec leur finalizer : ArgoCD supprime les objets qu'il possède)…"
  # TOUTES les Applications du namespace (il appartient à ce script), pas une liste écrite à la
  # main : l'enrôlement de l'exploitant en compte 4 depuis demo-source, et la 4e, laissée avec son
  # finalizer une fois le contrôleur parti, bloquait la suppression du namespace (relevé le 2026-12-08 :
  # namespace « Terminating », réinstallation d'ArgoCD refusée au passage suivant).
  k -n "$ARGO_NS" delete applications.argoproj.io --all \
     --ignore-not-found --wait=true --timeout=5m >/dev/null 2>&1
  # Une Application restée là (contrôleur déjà arrêté) : finalizer retiré, sinon le namespace ne part pas.
  for a in $(k -n "$ARGO_NS" get applications.argoproj.io -o name 2>/dev/null); do
    k -n "$ARGO_NS" patch "$a" --type merge -p '{"metadata":{"finalizers":null}}' >/dev/null 2>&1
  done
  k -n "$ARGO_NS" delete appproject tenant-graal --ignore-not-found >/dev/null 2>&1
  k delete ns "$ARGO_NS" --ignore-not-found --wait=false >/dev/null 2>&1
  docker rm -f "$GITD" >/dev/null 2>&1
  ok "retiré. Pour revenir à la boucle locale documentée : dev/k3d/platform/up.sh"
}

[ "${1:-}" = "--down" ] && { down; exit 0; }

k cluster-info >/dev/null 2>&1 || die "cluster $CTX injoignable (→ dev/k3d/up.sh)"
[ -n "$APPS_DIR" ] && [ -d "$APPS_DIR" ] \
  || die "enrôlement de l'exploitant absent ($APPS_DIR) : GRAAL_EXPLOITANT_DIR ou GRAAL_ARGOCD_APPS_DIR"
git -C "$EXPLOITANT_DIR" rev-parse HEAD >/dev/null 2>&1 \
  || die "$EXPLOITANT_DIR n'est pas un dépôt git (le daemon le sert comme deuxième source, ref: values)"

# ── 1. ArgoCD, la version de la plateforme ───────────────────────────────────────────────────
if ! k -n "$ARGO_NS" get deploy argocd-repo-server >/dev/null 2>&1; then
  log "installation d'ArgoCD $ARGO_VERSION dans $ARGO_NS…"
  k create ns "$ARGO_NS" --dry-run=client -o yaml | k apply -f - >/dev/null
  k -n "$ARGO_NS" apply -f \
    "https://raw.githubusercontent.com/argoproj/argo-cd/$ARGO_VERSION/manifests/install.yaml" >/dev/null \
    || die "installation d'ArgoCD impossible (réseau ?)"
fi
for d in argocd-repo-server argocd-server; do
  k -n "$ARGO_NS" rollout status "deploy/$d" --timeout=10m >/dev/null || die "$d n'est pas prêt"
done
k -n "$ARGO_NS" rollout status statefulset/argocd-application-controller --timeout=10m >/dev/null 2>&1
ok "ArgoCD $ARGO_VERSION prêt"

# ── 2. Le dépôt, servi sur le réseau du cluster ──────────────────────────────────────────────
# `git daemon` plutôt que le vrai GitHub : le dépôt est privé, ArgoCD aurait besoin
# d'identifiants, et surtout on veut éprouver le TRAVAIL EN COURS, pas ce qui est poussé.
# `safe.directory` : sans lui, git refuse un dépôt dont l'uid diffère (« dubious ownership »)
# et le daemon répond « Could not read from remote repository » — sans dire pourquoi.
# Un daemon d'avant la séparation des dépôts (sans /srv/exploitant) est recréé.
if docker inspect "$GITD" >/dev/null 2>&1 \
   && ! docker inspect -f '{{range .Mounts}}{{.Destination}} {{end}}' "$GITD" | grep -q /srv/exploitant; then
  docker rm -f "$GITD" >/dev/null 2>&1
fi
if ! docker inspect "$GITD" >/dev/null 2>&1; then
  log "git daemon sur le réseau k3d-graal (dépôts en lecture seule)…"
  docker run -d --name "$GITD" --network k3d-graal --entrypoint sh \
    -v "$REPO_ROOT:/srv/graal:ro" -v "$EXPLOITANT_DIR:/srv/exploitant:ro" alpine:3.21 \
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
BRANCHE="$(git -C "$REPO_ROOT" branch --show-current)"
ok "dépôt servi sur git://$GITD/graal (branche $BRANCHE, ${REV:0:8})"

# ── 3. L'AppProject : COPIE de celui de la plateforme (locataire `graal`) ───────────────────
# Seuls `destinations[].server` (in-cluster) et `sourceRepos` (le daemon) changent. Les
# restrictions sont identiques — c'est tout l'intérêt.
k apply -f - >/dev/null <<YAML || die "AppProject refusé"
apiVersion: argoproj.io/v1alpha1
kind: AppProject
metadata: {name: tenant-graal, namespace: $ARGO_NS}
spec:
  description: "graal — COPIE k3d des restrictions de l'AppProject de la plateforme"
  sourceRepos: ['git://$GITD/graal', 'git://$GITD/exploitant']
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
ok "AppProject tenant-graal (mêmes restrictions que la plateforme)"

# ── 4. Les releases Helm cèdent la place ─────────────────────────────────────────────────────
for r in graal graal-keycloak graal-postgres; do
  helm --kube-context "$CTX" -n "$NS" status "$r" >/dev/null 2>&1 || continue
  log "helm uninstall $r (ArgoCD va le redéployer depuis git)…"
  helm --kube-context "$CTX" -n "$NS" uninstall "$r" --wait --timeout 5m >/dev/null 2>&1
done

# ── 5. Les Applications, DÉRIVÉES DES VRAIS FICHIERS D'ENRÔLEMENT ────────────────────────────
# On ne les réécrit pas à la main : on lit `$APPS_DIR/*.yaml`, ceux que l'ApplicationSet
# de la plateforme lira. Un écart entre ce test et la réalité serait un test qui ne teste rien.
# Seul ajout : le fichier de values LOCAL de k3d, en second (images importées, pas de Harbor).
python3 - "$APPS_DIR" "$GITD" "$ARGO_NS" "$NS" > /tmp/argocd-test-apps.yaml <<'PY' || die "génération des Applications impossible"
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
    - repoURL: git://{gitd}/exploitant
      targetRevision: HEAD
      ref: values
  destination: {{server: https://kubernetes.default.svc, namespace: {ns}}}
  syncPolicy:
    automated: {{prune: true, selfHeal: true}}
    retry: {{limit: 5, backoff: {{duration: 30s}}}}""")
PY
k apply -f /tmp/argocd-test-apps.yaml >/dev/null 2>&1 || die "Applications refusées"
ok "$(grep -c '^kind: Application$' /tmp/argocd-test-apps.yaml) Applications créées depuis $APPS_DIR (targetRevision lue dans les fichiers)"

# ── 6. On attend la convergence, et on la DIT ────────────────────────────────────────────────
log "attente de Synced/Healthy sur toutes (≤ 15 min)…"
# ⚠️ ON EXIGE L'ÉTAT POSITIF, on ne se contente pas de l'absence d'état négatif.
# Écrite d'abord en `case *OutOfSync*|*Progressing*) attendre ;; *) c'est bon ;;`, cette
# attente a rendu VERT sur trois Applications dont le `status` n'existait pas encore :
# le jsonpath sortait « graal-app-dev=/ … », qui ne matche aucun motif négatif, donc le
# `*)` concluait « convergé ». Un verdict tiré de l'absence de signal n'est pas un verdict.
# On compte donc les Applications, et on exige que CHACUNE soit exactement `Synced/Healthy`.
attendu="$(k -n "$ARGO_NS" get applications -o name 2>/dev/null | wc -l | tr -d ' ')"
[ "${attendu:-0}" -ge 3 ] || die "moins de 3 Applications présentes ($attendu) — rien à attendre"
fini=0
for i in $(seq 1 90); do
  bons="$(k -n "$ARGO_NS" get applications \
            -o jsonpath='{range .items[*]}{.status.sync.status}/{.status.health.status}{"\n"}{end}' 2>/dev/null \
          | grep -cx 'Synced/Healthy')"
  [ "${bons:-0}" -eq "$attendu" ] && { fini=1; break; }
  sleep 10
done
k -n "$ARGO_NS" get applications \
  -o custom-columns='APPLICATION:.metadata.name,SYNC:.status.sync.status,HEALTH:.status.health.status,PHASE:.status.operationState.phase,REVISION:.status.sync.revision'
[ "$fini" = "1" ] || die "$bons/$attendu Application(s) en Synced/Healthy après 15 min — kubectl -n $ARGO_NS describe app <nom>"
ok "$attendu/$attendu Applications en Synced/Healthy sur ${REV:0:8}"

# ── 7. Le jeton du SA, que le uninstall a invalidé ───────────────────────────────────────────
# ⚠️ PAR LE HELPER, PAS PAR UNE COPIE LOCALE. Ce script avait son propre `cat > $SA_KUBECONFIG`,
# et il l'écrivait en style FLOW (`cluster: {server: …}`) — exactement le défaut que
# `write_sa_kubeconfig_lib()` de `dev/lib/common.sh` documente et évite. Conséquence mesurée le
# 2026-09-27, après un déploiement ArgoCD pourtant 3/3 Synced/Healthy : `dev/smoke/smoke.sh`
# réécrit l'adresse du serveur par un `sed "s|^\( *server: \).*|…|"` avant de ranger le
# kubeconfig dans l'infrastructure ; en style flow AUCUNE ligne ne commence par `server: `, le sed
# ne matche pas, l'infrastructure part avec l'adresse de l'HÔTE (`127.0.0.1:6550`) et le conteneur
# graal-api compose vers lui-même. R1 du smoke rend alors **500 UNKNOWN** après 80 s.
#
# Le correctif de fond n'est pas de réécrire le bloc en style bloc ici : c'est de ne plus avoir
# deux écrivains. Un défaut corrigé dans un helper et laissé dans sa copie revient toujours.
if write_sa_kubeconfig_lib "$CTX" "$SA_KUBECONFIG"; then
  ok "kubeconfig du SA graal-api régénéré (sinon I8 et P7 du smoke tombent)"
else
  warn "kubeconfig du SA non régénéré : I8 et P7 du smoke tomberont — dev/k3d/up.sh le repose"
fi

printf '\n'
log "suite : dev/smoke/smoke.sh --k3d      (15 contrôles attendus verts)"
log "retour à la boucle locale : dev/k3d/argocd-test.sh --down puis dev/k3d/platform/up.sh"
