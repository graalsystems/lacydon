#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Brings up the graal PLATFORM on the local k3d cluster: the three charts of deploy/,
# as they are, plus what the target platform provides and k3d does not have.
#
#   dev/k3d/up.sh              # first: the cluster, the namespaces, RBAC, PSA
#   dev/k3d/platform/up.sh     # then: this script
#
# Idempotent. Touches ONLY the k3d-graal context. No image is pushed
# anywhere other than this cluster.
#
# ── What this script adds, and why ──────────────────────────────────────────────
# | Object                       | On the platform                   | Here           |
# |------------------------------|-----------------------------------|----------------|
# | Zalando operator             | cluster addon                     | helm, own ns   |
# | Kyverno + `spilo-restricted` | platform/kyverno-policies         | helm + manifest|
# | NGINX controller (VS CRD)    | bare-metal                        | helm, own ns   |
# | Secret `graal-app-secrets`   | host platform ← Infisical /app    | generated here |
# | cert-manager + `graal-issuer` | addon + host platform (OVH dns01) | helm + self-signed Issuer |
#
# The generated values are written to dev/.env (gitignored, chmod 600): they are
# therefore stable from one run to the next and readable by the other scripts of dev/.
set -euo pipefail
# shellcheck source=../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../lib/common.sh"
wait_for_lock stack-a

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CHARTS="$REPO_ROOT/deploy"
# The operator's profile (values-dev) lives in their deployment repository (dev/lib/common.sh).
EXP="$OPERATOR_DIR/deploy"
operator_values graal values-dev.yaml >/dev/null || exit 1
NS=graal

# Pinned addon versions: those of the target platform.
PG_OPERATOR_CHART_VERSION="1.15.1"
KYVERNO_CHART_VERSION="3.2.6"
NGINX_IC_CHART_VERSION="2.7.3"
CERT_MANAGER_VERSION="v1.16.2"
SPILO_IMAGE="ghcr.io/zalando/spilo-17:4.0-p3"   # = the platform's configGeneral.docker_image

need docker kubectl helm openssl

k() { kubectl --context "$K3D_CONTEXT" "$@"; }
h() { helm --kube-context "$K3D_CONTEXT" "$@"; }
ok() { printf '%s\n' "${C_GREEN}✔${C_OFF} $*"; }

k get ns "$NS" >/dev/null 2>&1 || die "namespace $NS missing: run dev/k3d/up.sh first"

# --- 1. platform images, loaded into the cluster -----------------------------------------------
# Built by dev/k3d/platform/build-images.sh. Never pushed to Harbor.
#
# The RUNTIME images are imported UNDER THEIR HARBOR NAME — the one the backend resolves by
# default (GRAAL_RUNTIME_IMAGE_*, ADR 0016). No local override: the k3d rendering targets exactly
# the dev images, and `imagePullPolicy: IfNotPresent` finds them in containerd. Built and
# tagged by `dev/push-images.sh --runtime --dry-run` (never pushed from here).
RUNTIME_IMAGES=(
  registry.example.com/graal-runtime/python:3.11
  registry.example.com/graal-runtime/toolbox:3.21
  registry.example.com/graal-runtime/spark-py:3.5.9
)
# The platform's Trino (ADR 0020 §3), UNDER ITS HARBOR NAME (Docker Hub proxy cache, as in
# cluster): the upstream image `trinodb/trino:<tag>` is tagged locally, never pulled from Harbor.
TRINO_TAG="483"
TRINO_IMAGE="registry.example.com/dockerhub-proxy/trinodb/trino:$TRINO_TAG"
RUNTIME_IMAGES+=("$TRINO_IMAGE")
REIMPORTED=0
tag_trino_image() {
  docker image inspect "$TRINO_IMAGE" >/dev/null 2>&1 && return 0
  docker image inspect "trinodb/trino:$TRINO_TAG" >/dev/null 2>&1 \
    || docker pull -q "trinodb/trino:$TRINO_TAG" >/dev/null \
    || die "image trinodb/trino:$TRINO_TAG not found (docker pull)"
  docker tag "trinodb/trino:$TRINO_TAG" "$TRINO_IMAGE"
}
import_images() {
  local missing=() img
  tag_trino_image
  for img in graal-api:bringup graal-lowcode:bringup graal-console:bringup graal-mcp:bringup graal-mlflow:bringup graal-llm-cpu:bringup \
             "$SPILO_IMAGE" quay.io/keycloak/keycloak:26.7.4 "${RUNTIME_IMAGES[@]}"; do
    docker image inspect "$img" >/dev/null 2>&1 || missing+=("$img")
  done
  [ ${#missing[@]} -eq 0 ] || die "images missing from the docker daemon: ${missing[*]} (→ dev/k3d/platform/build-images.sh; runtime: dev/push-images.sh --runtime --dry-run)"
  # `k3d image import` is slow (≈ 2.5 GiB): what is already in containerd is skipped.
  #
  # ⚠️ THE LIST IS READ ONCE, INTO A VARIABLE. A `ctr images ls | grep -q`
  # under `set -o pipefail` is a trap: `grep -q` exits at the FIRST result, `ctr`
  # receives SIGPIPE, the pipeline status becomes non-zero — and the `||`
  # fires although the image was there. Symptom: 2.5 GiB reimported at
  # every execution, with nothing wrong on screen.
  # ┌─ THE TAG IS NOT ENOUGH: IT IS THE DIGEST THAT SAYS WHETHER IT IS THE RIGHT IMAGE ───────────┐
  # │ This test only compared the NAMES. Once `graal-api:bringup` was present in containerd,      │
  # │ it was never reimported again — and the cluster kept running the binary                     │
  # │ from BEFORE, indefinitely, while `build-images.sh` conscientiously rebuilt an               │
  # │ image that nobody loaded.                                                                   │
  # │                                                                                             │
  # │ Measured on 2026-09-26: `smoke --k3d` 15/15 GREEN on a platform that was running the        │
  # │ previous day's jar. Discovered only by creating a tenant through the in-cluster API, which  │
  # │ returned a 501 fixed that very morning — the trace pointed to a line of code that no        │
  # │ longer existed.                                                                             │
  # │ A green check on the wrong binary is worse than a red check.                                │
  # │                                                                                             │
  # │ So the DIGESTS are compared. `crictl images -o json` gives the `id` of each containerd      │
  # │ image; `docker image inspect --format '{{.Id}}'` gives the daemon's. When they differ,      │
  # │ it is reimported — and since the TAG is unchanged, Kubernetes would restart nothing         │
  # │ on its own: the rollout is forced.                                                          │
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
      log "different digest for $img (containerd ${remote_id:7:12} ≠ daemon ${local_id:7:12}) → reimport"
      todo+=("$img")
      REIMPORTED=1
    fi
  done
  if [ ${#todo[@]} -gt 0 ]; then
    log "import into k3d: ${todo[*]}"
    k3d image import -c "$K3D_CLUSTER" "${todo[@]}" >/dev/null
  fi
  ok "images present in containerd, digests verified (11: platform, MCP, MLflow, database, identity, runtime, Trino)"
}

# --- 2. platform addons missing from k3d -------------------------------------------------------
# The Zalando operator chart: the GRAAL_PG_OPERATOR_CHART archive if given (the copy
# vendored by a platform), otherwise Zalando's UPSTREAM repository, at the same pinned version.
pg_operator_chart() { # <version>
  if [ -n "${GRAAL_PG_OPERATOR_CHART:-}" ]; then
    [ -f "$GRAAL_PG_OPERATOR_CHART" ] || die "GRAAL_PG_OPERATOR_CHART : archive not found ($GRAAL_PG_OPERATOR_CHART)"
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
  ok "Zalando operator $PG_OPERATOR_CHART_VERSION (ns postgres-operator)"
}

ensure_kyverno() {
  # ⚠️ NOT A CONVENIENCE. Without the `spilo-restricted` ClusterPolicy, the operator's
  # StatefulSet creates NO pod in a PSA restricted namespace (measured).
  #
  # ⚠️ The `--set …Cleanup.enabled=false` are not housekeeping: all the cleanup hooks
  # and CronJobs of chart 3.2.6 pull `bitnami/kubectl:1.28.5`, an image
  # that NO LONGER EXISTS on Docker Hub (Bitnami withdrew its public images in
  # 2025). Left enabled, the post-upgrade hook stays in ImagePullBackOff and
  # `helm --wait` blocks until the timeout. Here only the MUTATION webhook
  # is needed.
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
  # Brings the `k8s.nginx.org` CRDs (VirtualServer) AND real routing: that is what
  # makes it possible to exercise the charts' VirtualServer, not just render it.
  #
  # ⚠️ `enableCertManager=true` is MANDATORY: both charts declare
  # `spec.tls.cert-manager.issuer`, and the controller REFUSES that field when its
  # integration is off —
  #   spec.tls.cert-manager: Forbidden: field requires cert-manager enablement
  # The VirtualServer goes to State=Invalid and the host is never served.
  #
  # ⚠️ `enableSnippets=true` as on the target platform. With the chart default
  # (`false`), the `server-snippets` of `deploy/keycloak` — the one that returns 404 on
  # the root of the identity host — is SILENTLY IGNORED: no refusal, no
  # warning in the VirtualServer status, and `/` redirects to the
  # Keycloak administration console. Measured.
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
  ok "NGINX controller $NGINX_IC_CHART_VERSION (VirtualServer CRDs + routing)"
}

ensure_cert_manager() {
  # The host platform returns a NAMESPACED Issuer `graal-issuer` (dns01, zone
  # graal.systems). Here: cert-manager + a self-signed Issuer with the same NAME — so the
  # charts need to know nothing about the difference.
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
  ok "cert-manager $CERT_MANAGER_VERSION + namespaced Issuer graal-issuer (self-signed)"
}

# --- 3. what the host platform / Infisical / cert-manager set up elsewhere -----------------------------
gen() { openssl rand -hex 16; }

# remember <KEY> [value]  → reuses dev/.env if the key is there, otherwise generates it and writes it.
remember() {
  local key=$1 val="${2:-}"
  local cur; cur="$(env_get "$key")"
  if [ -n "$cur" ]; then printf '%s' "$cur"; return; fi
  [ -n "$val" ] || val="$(gen)"
  env_set "$key" "$val"
  printf '%s' "$val"
}

ensure_app_secrets() {
  # Local equivalent of the `graal-app-secrets` Secret that the host platform materializes
  # from Infisical /app (ADR 0002). The values are LOCAL and disposable.
  #
  # ⚠️ Two families of keys here:
  #   - those of the backend/ENV.md contract (Infisical names);
  #   - the SAME values under the `GRAAL_*` names that the application actually reads.
  #     This is the workaround for the "variable names" defect (README.md §defects).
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
  # The platform's Trino (backend/ENV.md §1): JWT key shared with graal-api (dev/api-image.sh
  # reads it back here), internal secret, and — locally — the SeaweedFS account for the Iceberg bucket.
  local trino_jwt trino_shared
  trino_jwt="$(remember TRINO_JWT_KEY "$(openssl rand -base64 48 | tr -d '\n')")"
  trino_shared="$(remember TRINO_SHARED_SECRET "$(openssl rand -base64 48 | tr -d '\n')")"
  # Workspaces (ADR 0028) and the Iceberg façade of runs (ADR 0029): optional for the chart,
  # but when absent, workspaces answer 501 and no run gets the catalog — k3d then proved
  # neither (found by checks/secrets-k3d.py on 2026-10-03).
  # DERIVED from the already remembered salt (HMAC: the salt as KEY, one label per use as message),
  # without writing anything to dev/.env:
  # stable from one run to the next, distinct from one another. A value set in dev/.env wins.
  local ws_key iceberg_key altcha_key
  ws_key="$(env_get WORKSPACE_SESSION_KEY)"
  [ -n "$ws_key" ] || ws_key="$(printf '%s' k3d-workspace-session | openssl dgst -sha256 -mac HMAC -macopt "key:$salt" -binary | base64 | tr -d '\n')"
  iceberg_key="$(env_get ICEBERG_RUN_TOKEN_KEY)"
  [ -n "$iceberg_key" ] || iceberg_key="$(printf '%s' k3d-iceberg-run-token | openssl dgst -sha512 -mac HMAC -macopt "key:$salt" -binary | base64 | tr -d '\n')"
  # SEC-8 (2026-10-06): ALTCHA challenge key for tickets without an account
  # (api.requiredSecretKeys), derived likewise.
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
  ok "Secret graal-app-secrets (local equivalent of Infisical /app)"
}

# ⚠️ `dev/k3d/manifests/10-serviceaccounts.yaml` ALREADY creates the `graal-api`
# ServiceAccount in the `graal` namespace — because `dev/k3d/up.sh` needs it
# to issue the restricted kubeconfig, BEFORE any chart. But on the target
# infrastructure this SA belongs to the chart (`deploy/graal/templates/serviceaccount.yaml`).
# Helm therefore refuses to install: "exists and cannot be imported into the current
# release". It is given the adoption markers rather than removing the object
# from the mirror (up.sh must remain usable on its own) or removing it from the chart (it is
# in its place there: it is the SUBJECT of the RoleBinding set up by the platform).
adopt_serviceaccount() {
  k -n "$NS" get sa "$1" >/dev/null 2>&1 || return 0
  k -n "$NS" annotate sa "$1" meta.helm.sh/release-name=graal meta.helm.sh/release-namespace="$NS" --overwrite >/dev/null
  k -n "$NS" label sa "$1" app.kubernetes.io/managed-by=Helm --overwrite >/dev/null
}

# --- 4. the three charts, as they are + a LOCAL override ----------------------------------------
deploy_postgres() {
  h upgrade --install graal-postgres "$CHARTS/postgres" -n "$NS" \
    -f "$EXP/postgres/values-dev.yaml" -f "$HERE/values/postgres-local.yaml" >/dev/null
  log "waiting for the PostgreSQL cluster (Zalando operator)…"
  # NOT `rollout status`: the operator's StatefulSet uses the `OnDelete`
  # strategy, and `rollout status` can only read `RollingUpdate`
  # ("rollout status is only available for RollingUpdate strategy type").
  k -n "$NS" wait --for=condition=Ready pod -l "cluster-name=graal-postgres-cluster" --timeout=10m >/dev/null
  ok "PostgreSQL: graal-postgres-cluster ready (graal + keycloak databases)"
}

# The application password is GENERATED by the operator (ADR 0003). The CHART now
# reads this Secret directly and presents it to the application under the names
# it reads (GRAAL_DB_USERNAME / GRAAL_DB_PASSWORD, `env:` with secretKeyRef).
# The manual copy that lived here was the second half of the "variable names"
# workaround: it no longer has any reason to exist, and redoing it would overwrite
# a value that the chart already manages.

deploy_keycloak() {
  h upgrade --install graal-keycloak "$CHARTS/keycloak" -n "$NS" \
    -f "$EXP/keycloak/values-dev.yaml" -f "$HERE/values/keycloak-local.yaml" >/dev/null
  log "waiting for Keycloak (import of the admin realm)…"
  k -n "$NS" wait --for=condition=Ready pod -l "app.kubernetes.io/name=keycloakx" --timeout=8m >/dev/null
  ok "Keycloak: admin realm imported"
}

# The bucket of the Iceberg tables (`trino.catalog.warehouse`). On the platform, this is an RGW
# operation (Vincent's action); here, the SeaweedFS of dev/compose.yaml. Idempotent.
# And that of the MLflow artifacts (`mlflow.artifacts.bucket`, ADR 0042 §3), same operation.
bucket_present() {
  printf 's3.bucket.list\n' | docker exec -i graal-dev-seaweedfs-1 weed shell 2>/dev/null \
    | grep -qE "^[[:space:]]*$1[[:space:]]"
}
ensure_bucket() {
  docker inspect graal-dev-seaweedfs-1 >/dev/null 2>&1 \
    || die "container graal-dev-seaweedfs-1 missing: docker compose -f dev/compose.yaml up -d --wait"
  if bucket_present "$1"; then
    ok "bucket s3://$1 present (SeaweedFS)"
    return
  fi
  printf 's3.bucket.create -name %s\n' "$1" | docker exec -i graal-dev-seaweedfs-1 weed shell >/dev/null 2>&1 || true
  bucket_present "$1" || die "bucket s3://$1 not created in SeaweedFS"
  ok "bucket s3://$1 created (SeaweedFS)"
}
ensure_iceberg_bucket() { ensure_bucket graal-iceberg; }
ensure_mlflow_bucket() { ensure_bucket graal-mlflow; }

deploy_graal() {
  adopt_serviceaccount graal-api
  # A graal-run run has only the egress its NetworkPolicy allows (ADR 0019). In cluster,
  # S3 is opened to it by the platform policies; on k3d, nothing is: neither its libraries nor its
  # data (SeaweedFS on the host, `host.k3d.internal:8333`) — act 4 failed with "Could not
  # connect" (measured on 2026-10-04). The address depends on the docker network: read, not hard-coded.
  local k3d_host
  # Read from CoreDNS (`NodeHosts`), the very source that resolves it for the pods: the k3d node has
  # neither `getent` nor the entry in its /etc/hosts (measured on 2026-10-04). `|| true`: under
  # pipefail, a failure must end on the explicit `die`, not as a silent stop.
  k3d_host="$(k -n kube-system get cm coredns -o jsonpath='{.data.NodeHosts}' 2>/dev/null \
    | awk '$2 == "host.k3d.internal" {print $1; exit}' || true)"
  [ -n "$k3d_host" ] || die "address of host.k3d.internal not found (coredns ConfigMap, NodeHosts)"
  h upgrade --install graal "$CHARTS/graal" -n "$NS" \
    -f "$EXP/graal/values-dev.yaml" -f "$HERE/values/graal-local.yaml" \
    --set-string "api.runEgressCidrs=${k3d_host}/32:8333" >/dev/null
  log "waiting for graal-api (JVM + Spring context + Liquibase)…"
  k -n "$NS" rollout status deployment/graal-api --timeout=10m >/dev/null
  k -n "$NS" rollout status deployment/graal-lowcode --timeout=5m >/dev/null
  k -n "$NS" rollout status deployment/graal-console --timeout=5m >/dev/null
  k -n "$NS" rollout status deployment/graal-mcp --timeout=3m >/dev/null
  # Trino: the Zalando operator first creates the `trino` role and its Secret (the pod waits in
  # CreateContainerConfigError then restarts on its own), then Trino loads its plugins (~1 min).
  k -n "$NS" rollout status deployment/graal-trino-coordinator --timeout=8m >/dev/null
  # MLflow: the operator first creates the `mlflow` role and its Secret, then the server initializes its database.
  k -n "$NS" rollout status deployment/graal-mlflow --timeout=8m >/dev/null
  # The TAG is unchanged (`:bringup`): Kubernetes sees no reason to re-create a pod, even if
  # containerd now holds ANOTHER image. Without this rollout, a binary has just been imported that
  # nobody runs — the defect fixed in `import_images`, merely moved one notch.
  if [ "${REIMPORTED:-0}" = "1" ]; then
    log "images reimported: rollout forced (the tag did not change, Kubernetes would not do it)"
    k -n "$NS" rollout restart deploy/graal-api deploy/graal-lowcode deploy/graal-console deploy/graal-mcp deploy/graal-trino-coordinator deploy/graal-mlflow >/dev/null
    k -n "$NS" rollout status deploy/graal-api --timeout=8m >/dev/null
    k -n "$NS" rollout status deploy/graal-lowcode --timeout=4m >/dev/null
    k -n "$NS" rollout status deploy/graal-console --timeout=4m >/dev/null
  fi
  ok "graal-api + low-code + console + MCP + Trino + MLflow deployed"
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
  # The chart has just (re)created the `graal-api` ServiceAccount: the old token of the kubeconfig is
  # now worthless. Without this line, I8 and P7 of the smoke test fail right AFTER a successful
  # `up.sh` — measured on 2026-09-26. The function is in dev/lib/common.sh, with the full reason
  # (including the base64 copy of this kubeconfig that the seed stores INSIDE the `ce-cluster`
  # infrastructure).
  if write_sa_kubeconfig_lib "$K3D_CONTEXT" "$REPO_ROOT/dev/k3d/graal-api.kubeconfig" 2>/dev/null; then
    ok "kubeconfig of the graal-api SA regenerated (the chart re-created the ServiceAccount)"
    log "⚠️  the seed's infrastructure holds a COPY of it: re-create it, otherwise POST /jobs/{id}/runs"
    log "    returns 500 with the stale token — dev/seed/seed.py --steps infrastructure --kubeconfig …"
  else
    log "⚠️  SA kubeconfig not regenerated (graal-api SA missing?) — see dev/k3d/up.sh"
  fi
  printf '%s\n' "${C_GREEN}${C_BOLD}graal platform up on k3d${C_OFF} — checks: dev/smoke/smoke.sh --k3d"
}

main "$@"
