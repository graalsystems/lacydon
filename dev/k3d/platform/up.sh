#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Monte la PLATEFORME graal sur le cluster k3d local : les trois charts de deploy/,
# tels quels, plus ce que la plateforme cible fournit et que k3d n'a pas.
#
#   dev/k3d/up.sh              # d'abord : le cluster, les namespaces, le RBAC, PSA
#   dev/k3d/platform/up.sh     # ensuite : ce script
#
# Idempotent. Ne touche QUE le contexte k3d-graal. Aucune image n'est poussée
# ailleurs que dans ce cluster.
#
# ── Ce que ce script ajoute, et pourquoi ────────────────────────────────────────
# | Objet                        | Sur la plateforme                 | Ici            |
# |------------------------------|-----------------------------------|----------------|
# | opérateur Zalando            | addon du cluster                  | helm, ns dédié |
# | Kyverno + `spilo-restricted` | platform/kyverno-policies         | helm + manifest|
# | contrôleur NGINX (CRD VS)    | bare-metal                        | helm, ns dédié |
# | Secret `graal-app-secrets`   | la plateforme hôte ← Infisical /app      | généré ici     |
# | cert-manager + `graal-issuer` | addon + la plateforme hôte (dns01 OVH)   | helm + Issuer auto-signé |
#
# Les valeurs générées sont écrites dans dev/.env (gitignoré, chmod 600) : elles
# sont donc stables d'un run à l'autre et lisibles par les autres scripts de dev/.
set -euo pipefail
# shellcheck source=../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../lib/common.sh"
verrou_attendu pile-a

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CHARTS="$REPO_ROOT/deploy"
# Le profil de l'exploitant (values-dev) vit dans son dépôt de déploiement (dev/lib/common.sh).
EXP="$EXPLOITANT_DIR/deploy"
exploitant_values graal values-dev.yaml >/dev/null || exit 1
NS=graal

# Versions épinglées des addons : celles de la plateforme cible.
PG_OPERATOR_CHART_VERSION="1.15.1"
KYVERNO_CHART_VERSION="3.2.6"
NGINX_IC_CHART_VERSION="2.7.3"
CERT_MANAGER_VERSION="v1.16.2"
SPILO_IMAGE="ghcr.io/zalando/spilo-17:4.0-p3"   # = configGeneral.docker_image de la plateforme

need docker kubectl helm openssl

k() { kubectl --context "$K3D_CONTEXT" "$@"; }
h() { helm --kube-context "$K3D_CONTEXT" "$@"; }
ok() { printf '%s\n' "${C_GREEN}✔${C_OFF} $*"; }

k get ns "$NS" >/dev/null 2>&1 || die "namespace $NS absent : lancer d'abord dev/k3d/up.sh"

# --- 1. images de la plateforme, chargées dans le cluster --------------------------------------
# Construites par dev/k3d/platform/build-images.sh. Jamais poussées dans Harbor.
#
# Les images de RUNTIME sont importées SOUS LEUR NOM HARBOR — celui que le backend résout par
# défaut (GRAAL_RUNTIME_IMAGE_*, ADR 0016). Aucune surcharge locale : le rendu k3d vise exactement
# les images de dev, et `imagePullPolicy: IfNotPresent` les trouve dans containerd. Construites et
# étiquetées par `dev/push-images.sh --runtime --dry-run` (jamais poussées d'ici).
RUNTIME_IMAGES=(
  registry.example.com/graal-runtime/python:3.11
  registry.example.com/graal-runtime/toolbox:3.21
  registry.example.com/graal-runtime/spark-py:3.5.9
)
# Trino de la plateforme (ADR 0020 §3), SOUS SON NOM HARBOR (proxy-cache Docker Hub, comme en
# cluster) : l'image amont `trinodb/trino:<tag>` est étiquetée localement, jamais tirée de Harbor.
TRINO_TAG="483"
TRINO_IMAGE="registry.example.com/dockerhub-proxy/trinodb/trino:$TRINO_TAG"
RUNTIME_IMAGES+=("$TRINO_IMAGE")
REIMPORTED=0
tag_trino_image() {
  docker image inspect "$TRINO_IMAGE" >/dev/null 2>&1 && return 0
  docker image inspect "trinodb/trino:$TRINO_TAG" >/dev/null 2>&1 \
    || docker pull -q "trinodb/trino:$TRINO_TAG" >/dev/null \
    || die "image trinodb/trino:$TRINO_TAG introuvable (docker pull)"
  docker tag "trinodb/trino:$TRINO_TAG" "$TRINO_IMAGE"
}
import_images() {
  local missing=() img
  tag_trino_image
  for img in graal-api:bringup graal-lowcode:bringup graal-console:bringup graal-mcp:bringup graal-mlflow:bringup graal-llm-cpu:bringup \
             "$SPILO_IMAGE" quay.io/keycloak/keycloak:26.7.4 "${RUNTIME_IMAGES[@]}"; do
    docker image inspect "$img" >/dev/null 2>&1 || missing+=("$img")
  done
  [ ${#missing[@]} -eq 0 ] || die "images absentes du démon docker : ${missing[*]} (→ dev/k3d/platform/build-images.sh ; runtime : dev/push-images.sh --runtime --dry-run)"
  # `k3d image import` est long (≈ 2,5 Gio) : on saute ce qui est déjà dans containerd.
  #
  # ⚠️ LA LISTE EST LUE UNE FOIS, DANS UNE VARIABLE. Un `ctr images ls | grep -q`
  # sous `set -o pipefail` est un piège : `grep -q` sort au PREMIER résultat, `ctr`
  # reçoit SIGPIPE, le statut du pipeline devient non nul — et le `||` se
  # déclenche alors que l'image était bien là. Symptôme : 2,5 Gio réimportés à
  # chaque exécution, sans que rien ne soit faux à l'écran.
  # ┌─ LE TAG NE SUFFIT PAS : C'EST LE DIGEST QUI DIT SI C'EST LA BONNE IMAGE ───────────────────┐
  # │ Ce test ne comparait que les NOMS. Une fois `graal-api:bringup` présent dans containerd,   │
  # │ il n'était plus jamais réimporté — et le cluster continuait de faire tourner le binaire    │
  # │ d'AVANT, indéfiniment, pendant que `build-images.sh` reconstruisait consciencieusement une  │
  # │ image que personne ne chargeait.                                                            │
  # │                                                                                             │
  # │ Mesuré le 2026-09-26 : `smoke --k3d` 15/15 VERT sur une plateforme qui exécutait le jar de  │
  # │ la veille. Découvert seulement en créant un locataire par l'API en cluster, qui a rendu un  │
  # │ 501 corrigé le matin même — la trace pointait une ligne de code qui n'existait plus.        │
  # │ Un contrôle vert sur le mauvais binaire est pire qu'un contrôle rouge.                      │
  # │                                                                                             │
  # │ On compare donc les DIGESTS. `crictl images -o json` donne l'`id` de chaque image de        │
  # │ containerd ; `docker image inspect --format '{{.Id}}'` donne celui du démon. Quand ils      │
  # │ diffèrent, on réimporte — et comme le TAG est inchangé, Kubernetes ne redémarrerait rien    │
  # │ de lui-même : on force le rollout.                                                          │
  # └─────────────────────────────────────────────────────────────────────────────────────────────┘
  local todo=() present_json img local_id remote_id
  present_json="$(docker exec k3d-graal-server-0 crictl images -o json 2>/dev/null || printf '{}')"
  for img in graal-api:bringup graal-lowcode:bringup graal-console:bringup graal-mcp:bringup graal-mlflow:bringup graal-llm-cpu:bringup \
             "$SPILO_IMAGE" quay.io/keycloak/keycloak:26.7.4 "${RUNTIME_IMAGES[@]}"; do
    local_id="$(docker image inspect "$img" --format '{{.Id}}' 2>/dev/null || true)"
    remote_id="$(printf '%s' "$present_json" | python3 -c "
import sys, json
img = sys.argv[1]
try: d = json.load(sys.stdin)
except Exception: sys.exit(0)
for i in d.get('images') or []:
    for t in i.get('repoTags') or []:
        if t in (img, 'docker.io/library/' + img):
            print(i.get('id') or ''); sys.exit(0)
" "$img" 2>/dev/null || true)"
    if [ -z "$remote_id" ]; then
      todo+=("$img")
    elif [ -n "$local_id" ] && [ "$local_id" != "$remote_id" ]; then
      log "digest différent pour $img (containerd ${remote_id:7:12} ≠ démon ${local_id:7:12}) → réimport"
      todo+=("$img")
      REIMPORTED=1
    fi
  done
  if [ ${#todo[@]} -gt 0 ]; then
    log "import dans k3d : ${todo[*]}"
    k3d image import -c "$K3D_CLUSTER" "${todo[@]}" >/dev/null
  fi
  ok "images présentes dans containerd, digests vérifiés (11 : plateforme, MCP, MLflow, base, identité, runtime, Trino)"
}

# --- 2. addons de plateforme absents de k3d ------------------------------------------------------
# Le chart de l'opérateur Zalando : l'archive GRAAL_PG_OPERATOR_CHART si elle est donnée (la copie
# vendorée par une plateforme), sinon le dépôt AMONT de Zalando, à la même version épinglée.
pg_operator_chart() { # <version>
  if [ -n "${GRAAL_PG_OPERATOR_CHART:-}" ]; then
    [ -f "$GRAAL_PG_OPERATOR_CHART" ] || die "GRAAL_PG_OPERATOR_CHART : archive introuvable ($GRAAL_PG_OPERATOR_CHART)"
    printf '%s\n' "$GRAAL_PG_OPERATOR_CHART"
  else
    printf '%s\n' postgres-operator --repo https://opensource.zalando.com/postgres-operator/charts/postgres-operator --version "$1"
  fi
}

ensure_postgres_operator() {
  local -a chart
  mapfile -t chart < <(pg_operator_chart "$PG_OPERATOR_CHART_VERSION")
  h upgrade --install postgres-operator "${chart[@]}" -n postgres-operator --create-namespace \
      --set "configGeneral.docker_image=$SPILO_IMAGE" \
      --set "image.tag=v$PG_OPERATOR_CHART_VERSION" --wait --timeout 5m >/dev/null
  ok "opérateur Zalando $PG_OPERATOR_CHART_VERSION (ns postgres-operator)"
}

ensure_kyverno() {
  # ⚠️ PAS UN CONFORT. Sans la ClusterPolicy `spilo-restricted`, le StatefulSet de
  # l'opérateur ne crée AUCUN pod dans un namespace PSA restricted (mesuré).
  #
  # ⚠️ Les `--set …Cleanup.enabled=false` ne sont pas du ménage : tous les hooks
  # et CronJob de nettoyage du chart 3.2.6 tirent `bitnami/kubectl:1.28.5`, image
  # qui N'EXISTE PLUS sur Docker Hub (Bitnami a retiré ses images publiques en
  # 2025). Laissés actifs, le hook post-upgrade reste en ImagePullBackOff et
  # `helm --wait` bloque jusqu'au timeout. Ici on n'a besoin que du webhook de
  # MUTATION.
  h repo add kyverno https://kyverno.github.io/kyverno/ >/dev/null 2>&1 || true
  h repo update kyverno >/dev/null 2>&1 || true
  h upgrade --install kyverno kyverno/kyverno --version "$KYVERNO_CHART_VERSION" \
      -n kyverno --create-namespace \
      --set admissionController.replicas=1 \
      --set backgroundController.enabled=false \
      --set cleanupController.enabled=false \
      --set reportsController.enabled=false \
      --set webhooksCleanup.enabled=false \
      --set policyReportsCleanup.enabled=false \
      --set cleanupJobs.admissionReports.enabled=false \
      --set cleanupJobs.clusterAdmissionReports.enabled=false \
      --set cleanupJobs.ephemeralReports.enabled=false \
      --set cleanupJobs.clusterEphemeralReports.enabled=false \
      --set cleanupJobs.updateRequests.enabled=false \
      --wait --timeout 8m >/dev/null
  k apply -f "$HERE/manifests/" >/dev/null
  ok "Kyverno $KYVERNO_CHART_VERSION + ClusterPolicy spilo-restricted"
}

ensure_nginx_ic() {
  # Apporte les CRD `k8s.nginx.org` (VirtualServer) ET un vrai routage : c'est ce
  # qui permet d'éprouver le VirtualServer des charts, pas seulement de le rendre.
  #
  # ⚠️ `enableCertManager=true` est OBLIGATOIRE : les deux charts déclarent
  # `spec.tls.cert-manager.issuer`, et le contrôleur REFUSE ce champ quand son
  # intégration est éteinte —
  #   spec.tls.cert-manager: Forbidden: field requires cert-manager enablement
  # Le VirtualServer passe en State=Invalid et l'hôte n'est jamais servi.
  #
  # ⚠️ `enableSnippets=true` comme sur la plateforme cible. Avec le défaut du chart
  # (`false`), le `server-snippets` de `deploy/keycloak` — celui qui rend 404 sur
  # la racine de l'hôte d'identité — est IGNORÉ EN SILENCE : pas de refus, pas
  # d'avertissement dans le statut du VirtualServer, et `/` redirige vers la
  # console d'administration de Keycloak. Mesuré.
  h repo add nginx-stable https://helm.nginx.com/stable >/dev/null 2>&1 || true
  h repo update nginx-stable >/dev/null 2>&1 || true
  h upgrade --install nginx-ingress nginx-stable/nginx-ingress --version "$NGINX_IC_CHART_VERSION" \
      -n nginx-ingress --create-namespace \
      --set controller.service.type=ClusterIP \
      --set controller.enableCustomResources=true \
      --set controller.enableCertManager=true \
      --set controller.enableSnippets=true \
      --set controller.ingressClass.setAsDefaultIngress=true \
      --wait --timeout 8m >/dev/null
  ok "contrôleur NGINX $NGINX_IC_CHART_VERSION (CRD VirtualServer + routage)"
}

ensure_cert_manager() {
  # la plateforme hôte rend un Issuer NAMESPACÉ `graal-issuer` (dns01, zone
  # graal.systems). Ici : cert-manager + un Issuer auto-signé du même NOM — les
  # charts n'ont donc rien à savoir de l'écart.
  h repo add jetstack https://charts.jetstack.io >/dev/null 2>&1 || true
  h repo update jetstack >/dev/null 2>&1 || true
  h upgrade --install cert-manager jetstack/cert-manager --version "$CERT_MANAGER_VERSION" \
      -n cert-manager --create-namespace --set crds.enabled=true --wait --timeout 8m >/dev/null
  k apply -f - >/dev/null <<EOF
apiVersion: cert-manager.io/v1
kind: Issuer
metadata:
  name: graal-issuer
  namespace: $NS
spec:
  selfSigned: {}
EOF
  ok "cert-manager $CERT_MANAGER_VERSION + Issuer namespacé graal-issuer (auto-signé)"
}

# --- 3. ce que la plateforme hôte / Infisical / cert-manager posent ailleurs -----------------------------
gen() { openssl rand -hex 16; }

# remember <CLÉ> [valeur]  → réutilise dev/.env si la clé y est, sinon génère et l'y écrit.
remember() {
  local key=$1 val="${2:-}"
  local cur; cur="$(env_get "$key")"
  if [ -n "$cur" ]; then printf '%s' "$cur"; return; fi
  [ -n "$val" ] || val="$(gen)"
  env_set "$key" "$val"
  printf '%s' "$val"
}

ensure_app_secrets() {
  # Équivalent local du Secret `graal-app-secrets` que la plateforme hôte matérialise
  # depuis Infisical /app (ADR 0002). Les valeurs sont LOCALES et jetables.
  #
  # ⚠️ Deux familles de clés ici :
  #   - celles du contrat backend/ENV.md (noms d'Infisical) ;
  #   - les MÊMES valeurs sous les noms `GRAAL_*` que l'application lit vraiment.
  #     C'est le contournement du défaut « noms de variables » (README.md §défauts).
  local kc_user kc_pass fed seed internal salt s3_id s3_key s3_admin_id s3_admin_key admin_pass proxy_cookie
  kc_user="$(remember KEYCLOAK_ADMIN_USERNAME admin)"
  kc_pass="$(remember KEYCLOAK_ADMIN_PASSWORD)"
  fed="$(remember KEYCLOAK_FEDERATED_CLIENT_SECRET)"
  seed="$(remember GRAAL_SEED_CLIENT_SECRET)"
  internal="$(remember GRAAL_INTERNAL_CLIENT_SECRET)"
  salt="$(remember GRAAL_SECRETS_SALT_KEY)"
  admin_pass="$(remember PLATFORM_ADMIN_PASSWORD)"
  proxy_cookie="$(remember KEYCLOAK_PROXY_COOKIE_SECRET "$(openssl rand -hex 16)")"
  s3_id="$(remember S3_ACCESS_KEY_ID graal-dev)"
  s3_key="$(remember S3_SECRET_ACCESS_KEY graal-dev-secret)"
  s3_admin_id="$(remember S3_ADMIN_ACCESS_KEY_ID graal-dev)"
  s3_admin_key="$(remember S3_ADMIN_SECRET_ACCESS_KEY graal-dev-secret)"
  # Trino de la plateforme (backend/ENV.md §1) : clé JWT partagée avec graal-api (dev/api-image.sh
  # la relit ici), secret interne, et — en local — le compte SeaweedFS pour le bucket Iceberg.
  local trino_jwt trino_shared
  trino_jwt="$(remember TRINO_JWT_KEY "$(openssl rand -base64 48 | tr -d '\n')")"
  trino_shared="$(remember TRINO_SHARED_SECRET "$(openssl rand -base64 48 | tr -d '\n')")"
  # Espaces de travail (ADR 0028) et façade Iceberg des runs (ADR 0029) : facultatives pour le chart,
  # mais absentes, les espaces répondent 501 et aucun run n'obtient le catalogue — k3d ne prouvait
  # alors ni l'un ni l'autre (relevé par checks/secrets-k3d.py le 2026-10-03).
  # DÉRIVÉES du sel déjà mémorisé (HMAC : le sel en CLÉ, une étiquette par usage en message), sans
  # rien écrire dans dev/.env :
  # stables d'un run à l'autre, distinctes entre elles. Une valeur posée dans dev/.env l'emporte.
  local ws_key iceberg_key altcha_key
  ws_key="$(env_get WORKSPACE_SESSION_KEY)"
  [ -n "$ws_key" ] || ws_key="$(printf '%s' k3d-workspace-session | openssl dgst -sha256 -mac HMAC -macopt "key:$salt" -binary | base64 | tr -d '\n')"
  iceberg_key="$(env_get ICEBERG_RUN_TOKEN_KEY)"
  [ -n "$iceberg_key" ] || iceberg_key="$(printf '%s' k3d-iceberg-run-token | openssl dgst -sha512 -mac HMAC -macopt "key:$salt" -binary | base64 | tr -d '\n')"
  # SEC-8 (2026-10-06) : clé du défi ALTCHA des tickets sans compte (api.requiredSecretKeys), dérivée de même.
  altcha_key="$(env_get ALTCHA_HMAC_KEY)"
  [ -n "$altcha_key" ] || altcha_key="$(printf '%s' k3d-altcha-hmac | openssl dgst -sha256 -mac HMAC -macopt "key:$salt" -hex | sed 's/^.*= //')"

  k -n "$NS" create secret generic graal-app-secrets --dry-run=client -o yaml \
    --from-literal=KEYCLOAK_ADMIN_USERNAME="$kc_user" \
    --from-literal=KEYCLOAK_ADMIN_PASSWORD="$kc_pass" \
    --from-literal=KEYCLOAK_FEDERATED_CLIENT_ID=graal-broker \
    --from-literal=KEYCLOAK_FEDERATED_CLIENT_SECRET="$fed" \
    --from-literal=KEYCLOAK_PROXY_COOKIE_SECRET="$proxy_cookie" \
    --from-literal=GRAAL_SEED_CLIENT_SECRET="$seed" \
    --from-literal=GRAAL_INTERNAL_CLIENT_SECRET="$internal" \
    --from-literal=GRAAL_SECRETS_SALT_KEY="$salt" \
    --from-literal=ALTCHA_HMAC_KEY="$altcha_key" \
    --from-literal=PLATFORM_ADMIN_PASSWORD="$admin_pass" \
    --from-literal=S3_ACCESS_KEY_ID="$s3_id" \
    --from-literal=S3_SECRET_ACCESS_KEY="$s3_key" \
    --from-literal=S3_ADMIN_ACCESS_KEY_ID="$s3_admin_id" \
    --from-literal=S3_ADMIN_SECRET_ACCESS_KEY="$s3_admin_key" \
    --from-literal=SMTP_USERNAME=smoke \
    --from-literal=SMTP_PASSWORD=smoke \
    --from-literal=GRAAL_SMTP_USERNAME=smoke \
    --from-literal=GRAAL_SMTP_PASSWORD=smoke \
    --from-literal=GRAAL_SEED_USER_PASSWORD="$(remember GRAAL_SEED_USER_PASSWORD)" \
    --from-literal=GRAAL_KEYCLOAK_ADMIN_USERNAME="$kc_user" \
    --from-literal=GRAAL_KEYCLOAK_ADMIN_PASSWORD="$kc_pass" \
    --from-literal=GRAAL_KEYCLOAK_FEDERATED_CLIENT_SECRET="$fed" \
    --from-literal=GRAAL_S3_ADMIN_ACCESS_ID="$s3_admin_id" \
    --from-literal=GRAAL_S3_ADMIN_ACCESS_SECRET="$s3_admin_key" \
    --from-literal=GRAAL_PLATFORM_WORKSPACE_PROXY_COOKIE_SECRET="$proxy_cookie" \
    --from-literal=TRINO_JWT_KEY="$trino_jwt" \
    --from-literal=TRINO_SHARED_SECRET="$trino_shared" \
    --from-literal=WORKSPACE_SESSION_KEY="$ws_key" \
    --from-literal=ICEBERG_RUN_TOKEN_KEY="$iceberg_key" \
    --from-literal=TRINO_S3_ACCESS_KEY_ID="$s3_id" \
    --from-literal=TRINO_S3_SECRET_ACCESS_KEY="$s3_key" \
    --from-literal=MLFLOW_S3_ACCESS_KEY_ID="$s3_id" \
    --from-literal=MLFLOW_S3_SECRET_ACCESS_KEY="$s3_key" \
    | k apply -f - >/dev/null
  ok "Secret graal-app-secrets (équivalent local d'Infisical /app)"
}

# ⚠️ `dev/k3d/manifests/10-serviceaccounts.yaml` crée DÉJÀ le ServiceAccount
# `graal-api` dans le namespace `graal` — parce que `dev/k3d/up.sh` a besoin de
# lui pour émettre le kubeconfig restreint, AVANT tout chart. Or sur l'infra
# cible ce SA appartient au chart (`deploy/graal/templates/serviceaccount.yaml`).
# Helm refuse donc d'installer : « exists and cannot be imported into the current
# release ». On lui donne les marqueurs d'adoption plutôt que de retirer l'objet
# du miroir (up.sh doit rester utilisable seul) ou de le retirer du chart (il y
# est à sa place : c'est le SUJET du RoleBinding posé par la plateforme).
adopt_serviceaccount() {
  k -n "$NS" get sa "$1" >/dev/null 2>&1 || return 0
  k -n "$NS" annotate sa "$1" meta.helm.sh/release-name=graal meta.helm.sh/release-namespace="$NS" --overwrite >/dev/null
  k -n "$NS" label sa "$1" app.kubernetes.io/managed-by=Helm --overwrite >/dev/null
}

# --- 4. les trois charts, tels quels + une surcharge LOCALE ---------------------------------------
deploy_postgres() {
  h upgrade --install graal-postgres "$CHARTS/postgres" -n "$NS" \
    -f "$EXP/postgres/values-dev.yaml" -f "$HERE/values/postgres-local.yaml" >/dev/null
  log "attente du cluster PostgreSQL (opérateur Zalando)…"
  # PAS `rollout status` : le StatefulSet de l'opérateur est en stratégie
  # `OnDelete`, et `rollout status` ne sait lire que `RollingUpdate`
  # (« rollout status is only available for RollingUpdate strategy type »).
  k -n "$NS" wait --for=condition=Ready pod -l "cluster-name=graal-postgres-cluster" --timeout=10m >/dev/null
  ok "PostgreSQL : graal-postgres-cluster prêt (bases graal + keycloak)"
}

# Le mot de passe applicatif est GÉNÉRÉ par l'opérateur (ADR 0003). Le CHART lit
# maintenant ce Secret directement et le présente à l'application sous les noms
# qu'elle lit (GRAAL_DB_USERNAME / GRAAL_DB_PASSWORD, `env:` en secretKeyRef).
# La recopie manuelle qui vivait ici était la seconde moitié du contournement
# « noms de variables » : elle n'a plus lieu d'être, et la refaire écraserait
# une valeur que le chart gère déjà.

deploy_keycloak() {
  h upgrade --install graal-keycloak "$CHARTS/keycloak" -n "$NS" \
    -f "$EXP/keycloak/values-dev.yaml" -f "$HERE/values/keycloak-local.yaml" >/dev/null
  log "attente de Keycloak (import du realm admin)…"
  k -n "$NS" wait --for=condition=Ready pod -l "app.kubernetes.io/name=keycloakx" --timeout=8m >/dev/null
  ok "Keycloak : realm admin importé"
}

# Le bucket des tables Iceberg (`trino.catalog.warehouse`). Sur la plateforme, c'est un geste de
# RGW (action de Vincent) ; ici, SeaweedFS de dev/compose.yaml. Idempotent.
# Et celui des artefacts MLflow (`mlflow.artifacts.bucket`, ADR 0042 §3), même geste.
bucket_present() {
  printf 's3.bucket.list\n' | docker exec -i graal-dev-seaweedfs-1 weed shell 2>/dev/null \
    | grep -qE "^[[:space:]]*$1[[:space:]]"
}
ensure_bucket() {
  docker inspect graal-dev-seaweedfs-1 >/dev/null 2>&1 \
    || die "conteneur graal-dev-seaweedfs-1 absent : docker compose -f dev/compose.yaml up -d --wait"
  if bucket_present "$1"; then
    ok "bucket s3://$1 présent (SeaweedFS)"
    return
  fi
  printf 's3.bucket.create -name %s\n' "$1" | docker exec -i graal-dev-seaweedfs-1 weed shell >/dev/null 2>&1 || true
  bucket_present "$1" || die "bucket s3://$1 non créé dans SeaweedFS"
  ok "bucket s3://$1 créé (SeaweedFS)"
}
ensure_iceberg_bucket() { ensure_bucket graal-iceberg; }
ensure_mlflow_bucket() { ensure_bucket graal-mlflow; }

deploy_graal() {
  adopt_serviceaccount graal-api
  # Un run de graal-run n'a de sortie que ce que sa NetworkPolicy permet (ADR 0019). En cluster, le
  # S3 lui est ouvert par les policies de la plateforme ; sur k3d, rien : ni ses bibliothèques ni ses
  # données (SeaweedFS sur l'hôte, `host.k3d.internal:8333`) — l'acte 4 échouait en « Could not
  # connect » (mesuré le 2026-10-04). L'adresse dépend du réseau docker : relevée, pas écrite en dur.
  local hote_k3d
  # Lue dans CoreDNS (`NodeHosts`), la source même qui la résout pour les pods : le nœud k3d n'a ni
  # `getent` ni l'entrée dans son /etc/hosts (mesuré le 2026-10-04). `|| true` : sous pipefail, un
  # échec doit finir sur le `die` explicite, pas en arrêt muet.
  hote_k3d="$(k -n kube-system get cm coredns -o jsonpath='{.data.NodeHosts}' 2>/dev/null \
    | awk '$2 == "host.k3d.internal" {print $1; exit}' || true)"
  [ -n "$hote_k3d" ] || die "adresse de host.k3d.internal introuvable (ConfigMap coredns, NodeHosts)"
  h upgrade --install graal "$CHARTS/graal" -n "$NS" \
    -f "$EXP/graal/values-dev.yaml" -f "$HERE/values/graal-local.yaml" \
    --set-string "api.runEgressCidrs=${hote_k3d}/32:8333" >/dev/null
  log "attente de graal-api (JVM + contexte Spring + Liquibase)…"
  k -n "$NS" rollout status deployment/graal-api --timeout=10m >/dev/null
  k -n "$NS" rollout status deployment/graal-lowcode --timeout=5m >/dev/null
  k -n "$NS" rollout status deployment/graal-console --timeout=5m >/dev/null
  k -n "$NS" rollout status deployment/graal-mcp --timeout=3m >/dev/null
  # Trino : l'opérateur Zalando crée d'abord le rôle `trino` et son Secret (le pod attend en
  # CreateContainerConfigError puis repart seul), puis Trino charge ses greffons (~1 min).
  k -n "$NS" rollout status deployment/graal-trino-coordinator --timeout=8m >/dev/null
  # MLflow : l'opérateur crée d'abord le rôle `mlflow` et son Secret, puis le serveur initialise sa base.
  k -n "$NS" rollout status deployment/graal-mlflow --timeout=8m >/dev/null
  # Le TAG est inchangé (`:bringup`) : Kubernetes ne voit aucune raison de recréer un pod, même si
  # containerd porte maintenant une AUTRE image. Sans ce rollout, on vient d'importer un binaire que
  # personne n'exécute — le défaut corrigé dans `import_images`, simplement déplacé d'un cran.
  if [ "${REIMPORTED:-0}" = "1" ]; then
    log "images réimportées : rollout forcé (le tag n'a pas changé, Kubernetes ne le ferait pas)"
    k -n "$NS" rollout restart deploy/graal-api deploy/graal-lowcode deploy/graal-console deploy/graal-mcp deploy/graal-trino-coordinator deploy/graal-mlflow >/dev/null
    k -n "$NS" rollout status deploy/graal-api --timeout=8m >/dev/null
    k -n "$NS" rollout status deploy/graal-lowcode --timeout=4m >/dev/null
    k -n "$NS" rollout status deploy/graal-console --timeout=4m >/dev/null
  fi
  ok "graal-api + low-code + console + MCP + Trino + MLflow déployés"
}

main() {
  import_images
  ensure_postgres_operator
  ensure_kyverno
  ensure_cert_manager
  ensure_nginx_ic
  ensure_app_secrets
  ensure_iceberg_bucket
  ensure_mlflow_bucket
  deploy_postgres
  deploy_keycloak
  deploy_graal
  # Le chart vient de (re)créer le ServiceAccount `graal-api` : l'ancien jeton du kubeconfig ne
  # vaut plus rien. Sans cette ligne, I8 et P7 du smoke tombent juste APRÈS un `up.sh` réussi —
  # mesuré le 2026-09-26. La fonction est dans dev/lib/common.sh, avec la raison complète (dont
  # la copie base64 de ce kubeconfig que le seed range DANS l'infrastructure `ce-cluster`).
  if write_sa_kubeconfig_lib "$K3D_CONTEXT" "$REPO_ROOT/dev/k3d/graal-api.kubeconfig" 2>/dev/null; then
    ok "kubeconfig du SA graal-api régénéré (le chart a recréé le ServiceAccount)"
    log "⚠️  l'infrastructure du seed en porte une COPIE : la recréer, sinon POST /jobs/{id}/runs"
    log "    rend 500 avec le jeton périmé — dev/seed/seed.py --etapes infrastructure --kubeconfig …"
  else
    log "⚠️  kubeconfig du SA non régénéré (SA graal-api absent ?) — voir dev/k3d/up.sh"
  fi
  printf '%s\n' "${C_GREEN}${C_BOLD}plateforme graal montée sur k3d${C_OFF} — contrôles : dev/smoke/smoke.sh --k3d"
}

main "$@"
