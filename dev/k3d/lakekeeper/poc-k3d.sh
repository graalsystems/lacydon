#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# ┌─ HISTORICAL (ADR 0084) ───────────────────────────────────────────────────────────────────────────┐
# │ No longer works since the Polaris lot (ADR 0087): Lakekeeper, OpenFGA and the OPA bridge are      │
# │ removed from the chart (deploy/graal/files/opa-bridge/**, lakekeeper templates deleted). Kept as  │
# │ a record of the measurements of ADR 0084; see dev/k3d/polaris/ for the current POC. Still         │
# │ useful here: rgw.sh, rgw-session-policy.py, mirror-bucket.py.                                  │
# └───────────────────────────────────────────────────────────────────────────────────────────────────┘
printf '%s\n' "[$(basename "$0")] FAILED: historical (ADR 0084), no longer works since the Polaris lot (ADR 0087) — see dev/k3d/polaris/" >&2
exit 1
# The POC of ADR 0084 WITH graal-api, on stack A (compose + k3d), WITHOUT touching the `graal` release
# of the shared cluster: graal-api (branch image) runs as a container on its own port, as
# dev/api-image.sh does for each workstream; Lakekeeper, OpenFGA, the OPA bridge, a Trino 483 in
# `rest` mode and the RGW 20.2.4 run as containers plugged into the k3d cluster network: the `graal-run`
# runs reach them by their address on that network.
#
#   dev/lock.sh stack-a 90m -- dev/k3d/lakekeeper/poc-k3d.sh up        # brings up (graal-api:lakekeeper must exist)
#   dev/lock.sh stack-a 60m -- uv run --project dev/seed python dev/k3d/lakekeeper/poc-k3d.py   # the criteria
#   dev/lock.sh stack-a 10m -- dev/k3d/lakekeeper/poc-k3d.sh api rest  # graal-api in another state (poc-k3d.py does it)
#   dev/lock.sh stack-a 10m -- dev/k3d/lakekeeper/poc-k3d.sh down      # removes (the RGW stays)
#
# ┌─ WHY NOT THE CLUSTER'S `graal` RELEASE ──────────────────────────────────────────────────────────┐
# │ Switching the shared cluster's Trino to `rest` would break the workstream using it at the same   │
# │ time (JDBC catalog). Here, nothing of stack A is modified: the platform Trino stays on JDBC,     │
# │ the `iceberg` database is only READ (registration), except by the reverse reconciliation,        │
# │ which only writes the tables a POC run advanced in Lakekeeper.                                   │
# │ The chart render in `rest` mode is checked by deploy/check-charts.sh (layer 10); the             │
# │ configuration of each container here is that of this render (graal.lakekeeperEnv,                │
# │ graal.trinoRestCatalog, opa.yaml) apart from the addresses.                                      │
# └──────────────────────────────────────────────────────────────────────────────────────────────────┘
#
# The POC Trino presents the certificate of the k3d platform Trino (Secret graal-trino-tls, name
# `graal-trino`, network alias): graal-api verifies it with the authority dev/api-image.sh already
# mounts for it. JWT key: TRINO_JWT_KEY of dev/.env, the same as graal-api.
set -euo pipefail
# shellcheck source=../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../lib/common.sh"
wait_for_lock stack-a

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DATA="$REPO_ROOT/dev/data/lakekeeper-k3d"
PORT="${GRAAL_LK_API_PORT:-8195}"
API="graal-api-local-$PORT"
K3DNET="k3d-$K3D_CLUSTER"
LKNET=graal-rgw-poc
CONTAINERS=(lk-k3d-trino lk-k3d-opa lk-k3d-lakekeeper lk-k3d-openfga)
ok() { printf '%s\n' "${C_GREEN}✔${C_OFF} $*"; }
k() { kubectl --context "$K3D_CONTEXT" "$@"; }
need docker openssl kubectl curl

ip_on() { docker inspect "$1" -f "{{with index .NetworkSettings.Networks \"$2\"}}{{.IPAddress}}{{end}}"; }
running() { docker ps --format '{{.Names}}' | grep -qx "$1"; }
# Lakekeeper's /health, from the probe's issuer (same graal-rgw-poc network; the graal-api image has no curl).
lk_healthy() { docker exec lk-poc-issuer python -c 'import urllib.request; urllib.request.urlopen("http://lk-k3d-lakekeeper:8181/health", timeout=5)' >/dev/null 2>&1; }

down() {
  docker rm -f "${CONTAINERS[@]}" >/dev/null 2>&1 || true
  GRAAL_API_LOCAL_PORT="$PORT" "$REPO_ROOT/dev/api-image.sh" --stop || true
  ok "k3d POC removed (RGW and probe intact)"
}

secrets() {
  mkdir -p "$DATA"
  if [ ! -s "$DATA/secrets.env" ]; then
    umask 077
    local sk tc oc
    sk="$(openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 2>/dev/null | base64 -w0)"
    tc="$(openssl rand -hex 24)"; oc="$(openssl rand -hex 24)"
    {
      echo "LK_SIGNING=${sk}"
      echo "LK_TRINO=${tc}"
      echo "LK_OPA=${oc}"
    } > "$DATA/secrets.env"
  fi
  # shellcheck disable=SC1091
  . "$DATA/secrets.env"
  # shellcheck disable=SC1091
  . "$REPO_ROOT/dev/data/rgw-poc/keys.env"
  # shellcheck disable=SC1091
  . "$REPO_ROOT/dev/data/lakekeeper-probe/probe.env"
}

# graal-api of the branch in one of the three states of the switchover (ADR 0084 §5), driven by FLAGS
# as on dev: no administration route:
#   register: jdbc catalog, shadow registration (step 2): the periodic pass registers;
#   rest    : Lakekeeper master (step 4), EXPLAIN check off (step 5), POC Trino;
#   reverse : jdbc catalog, reverse reconciliation (rollback).
# Reconciliation every minute; its election is its own (advisory lock "…4C"): no
# other instance of the shared database carries this code, so this graal-api is its leader.
api_start() {
  local mode="$1" rgw subnet egress flags
  rgw="$(cat "$REPO_ROOT/dev/data/rgw-poc/k3d-ip")"
  subnet="$(docker network inspect "$K3DNET" -f '{{(index .IPAM.Config 0).Subnet}}')"
  egress="$(docker inspect graal-api-local-8191 --format '{{range .Config.Env}}{{println .}}{{end}}' 2>/dev/null \
    | sed -n 's/^GRAAL_RUN_NETWORK_POLICY_EGRESS_CIDRS=//p')"
  egress="${egress:+$egress,}$rgw/32:7480,$subnet:8181"   # Lakekeeper IP unknown before it starts: the k3d subnet, port 8181 only
  case "$mode" in
    register) flags="GRAAL_ICEBERG_CATALOG=jdbc GRAAL_ICEBERG_LAKEKEEPER_SHADOW_REGISTER=true" ;;
    rest)     flags="GRAAL_ICEBERG_CATALOG=rest GRAAL_DATAWAREHOUSE_TRINO_URL=https://graal-trino:8443 GRAAL_DATAWAREHOUSE_TRINO_PLAN_CHECK_ENABLED=false" ;;
    reverse)  flags="GRAAL_ICEBERG_CATALOG=jdbc GRAAL_ICEBERG_LAKEKEEPER_REVERSE=true" ;;
    *) die "unknown graal-api mode: $mode (register|rest|reverse)" ;;
  esac
  GRAAL_API_LOCAL_PORT="$PORT" GRAAL_API_EXTRA_ENV="$flags \
GRAAL_ICEBERG_LAKEKEEPER_URL=http://lk-k3d-lakekeeper:8181 \
GRAAL_ICEBERG_LAKEKEEPER_WAREHOUSE=graal \
GRAAL_ICEBERG_LAKEKEEPER_RECONCILE_INTERVAL=PT1M \
GRAAL_ICEBERG_OIDC_ISSUER=http://$API:8080/iceberg/oidc \
GRAAL_ICEBERG_CATALOG_SIGNING_KEY=${LK_SIGNING} \
GRAAL_ICEBERG_TRINO_CLIENT_SECRET=${LK_TRINO} \
GRAAL_ICEBERG_OPA_CLIENT_SECRET=${LK_OPA} \
GRAAL_ICEBERG_LAKEKEEPER_STORAGE_BUCKET=graal-iceberg \
GRAAL_ICEBERG_LAKEKEEPER_STORAGE_ENDPOINT=http://$rgw:7480 \
GRAAL_ICEBERG_LAKEKEEPER_STORAGE_STS_ROLE_ARN=arn:aws:iam:::role/graal-iceberg-tenant \
GRAAL_ICEBERG_LAKEKEEPER_S3_ACCESS_KEY=${POC_S3_ACCESS_KEY} \
GRAAL_ICEBERG_LAKEKEEPER_S3_SECRET_KEY=${POC_S3_SECRET_KEY} \
GRAAL_RUN_NETWORK_POLICY_EGRESS_CIDRS=$egress" "$REPO_ROOT/dev/api-image.sh" --tag lakekeeper
  for _ in $(seq 1 90); do curl -sf "http://127.0.0.1:$PORT/iceberg/oidc/.well-known/openid-configuration" >/dev/null && break; sleep 2; done
  curl -sf "http://127.0.0.1:$PORT/iceberg/oidc/.well-known/openid-configuration" >/dev/null || die "OIDC issuer of graal-api silent (docker logs $API)"
  ok "graal-api:lakekeeper ($mode) on 127.0.0.1:$PORT, issuer http://$API:8080/iceberg/oidc"
}

up() {
  docker image inspect graal-api:lakekeeper >/dev/null 2>&1 || die "image graal-api:lakekeeper missing (built under the heavy lock)"
  [ -s "$REPO_ROOT/dev/data/lakekeeper-probe/probe.env" ] || die "run dev/k3d/lakekeeper/probe.sh first (PostgreSQL and secrets of the Lakekeeper stack)"
  "$HERE/rgw.sh" --k3d
  secrets
  local rgw
  rgw="$(cat "$REPO_ROOT/dev/data/rgw-poc/k3d-ip")"

  # 1. The tables of stack A, copied KEY FOR KEY from SeaweedFS to the RGW: the metadata_location
  #    of the JDBC catalog (s3://graal-iceberg/…) then designate the same objects on both.
  uv run -q --with boto3 python -I "$HERE/mirror-bucket.py" \
    --source "http://127.0.0.1:$(setting GRAAL_S3_PORT 8333)" --source-key "$(setting S3_ACCESS_KEY "$(setting S3_ACCESS_KEY_ID graal-dev)")" \
    --source-secret "$(setting S3_SECRET_KEY "$(setting S3_SECRET_ACCESS_KEY graal-dev-secret)")" \
    --target http://127.0.0.1:7480 --bucket graal-iceberg --count-file "$DATA/objects-before"

  # 2. Fresh databases for Lakekeeper and OpenFGA (in the probe's PostgreSQL).
  docker exec -e P="${PROBE_PG}" lk-poc-pg sh -c 'for d in lakekeeper_k3d openfga_k3d; do
      psql -q -U postgres -tc "select 1 from pg_database where datname = '"'"'$d'"'"'" | grep -q 1 \
        || psql -q -U postgres -c "create database $d owner $(echo $d | cut -d_ -f1)"; done'

  # 3. OpenFGA, then Lakekeeper (AFTER graal-api: its issuer is the primary provider, required).
  local fga_env=(-e OPENFGA_DATASTORE_ENGINE=postgres -e "OPENFGA_DATASTORE_URI=postgres://10.231.77.30:5432/openfga_k3d?sslmode=disable"
                 -e OPENFGA_DATASTORE_USERNAME=openfga -e "OPENFGA_DATASTORE_PASSWORD=${PROBE_PG}")
  if ! running lk-k3d-openfga; then
    docker run --rm --network "$LKNET" "${fga_env[@]}" --user 65532 --read-only graal-openfga:v1.14.2 migrate >/dev/null 2>&1
    docker run -d --name lk-k3d-openfga --network "$LKNET" "${fga_env[@]}" -e OPENFGA_AUTHN_METHOD=preshared \
      -e "OPENFGA_AUTHN_PRESHARED_KEYS=${PROBE_FGA}" -e OPENFGA_PLAYGROUND_ENABLED=false -e OPENFGA_LOG_FORMAT=json -e OPENFGA_HTTP_ENABLED=false \
      --user 65532 --read-only graal-openfga:v1.14.2 run >/dev/null
  fi
  # On the cluster network TOO, as in the `graal` namespace: the refusal of the runs (HTTP cut off) is proven there.
  docker inspect lk-k3d-openfga --format '{{json .NetworkSettings.Networks}}' | grep -q "\"$K3DNET\"" \
    || docker network connect "$K3DNET" lk-k3d-openfga
  # Lakekeeper receives its k3d address BEFORE starting: we create it stopped, plug it in, read the IP.
  if ! docker inspect lk-k3d-lakekeeper >/dev/null 2>&1; then
    docker create --name lk-k3d-lakekeeper --network "$LKNET" --user 65532 --read-only --tmpfs /tmp \
      -e LAKEKEEPER__PG_HOST_W=10.231.77.30 -e LAKEKEEPER__PG_PORT=5432 -e LAKEKEEPER__PG_DATABASE=lakekeeper_k3d \
      -e LAKEKEEPER__PG_SSL_MODE=disable -e LAKEKEEPER__PG_USER=lakekeeper -e "LAKEKEEPER__PG_PASSWORD=${PROBE_PG}" \
      -e LAKEKEEPER__SECRET_BACKEND=postgres -e "LAKEKEEPER__PG_ENCRYPTION_KEY=${PROBE_ENC}" -e LAKEKEEPER__AUTHZ_BACKEND=openfga \
      -e "LAKEKEEPER__OPENFGA__ENDPOINT=http://$(ip_on lk-k3d-openfga "$LKNET"):8081" -e "LAKEKEEPER__OPENFGA__API_KEY=${PROBE_FGA}" \
      -e "LAKEKEEPER__OPENID_PROVIDER_URI=http://$API:8080/iceberg/oidc" -e LAKEKEEPER__OPENID_AUDIENCE=lakekeeper \
      -e LAKEKEEPER__OPENID_SCOPE=lakekeeper -e LAKEKEEPER__OPENID_SUBJECT_CLAIM=sub \
      -e 'LAKEKEEPER__INSTANCE_ADMINS=["oidc~graal-api"]' -e LAKEKEEPER__ENABLE_DEFAULT_PROJECT=true -e LAKEKEEPER__LISTEN_PORT=8181 \
      -e LAKEKEEPER__USE_X_FORWARDED_HEADERS=false -e LAKEKEEPER__SERVE_SWAGGER_UI=false -e LAKEKEEPER__UI__ENABLE_SURVEYS=false \
      -e RUST_LOG=info graal-lakekeeper:v0.14.1 serve >/dev/null
    docker network connect "$K3DNET" lk-k3d-lakekeeper
  fi
  # A container created but not started has no address ("invalid IP", measured): graal-api reaches it
  # by its NAME on the k3d network (Docker DNS); the run pods, by the IP read after startup.

  # 4. graal-api of the branch, in `register` mode (step 2: shadow registration, Trino on JDBC).
  api_start register

  # shellcheck disable=SC2046  # one -e option per variable, splitting intended
  docker run --rm --network "$LKNET" --user 65532 --read-only --tmpfs /tmp $(docker inspect lk-k3d-lakekeeper --format '{{range .Config.Env}}-e {{.}} {{end}}') \
    graal-lakekeeper:v0.14.1 migrate >/dev/null 2>&1 || die "Lakekeeper migration failed"
  docker start lk-k3d-lakekeeper >/dev/null
  for _ in $(seq 1 30); do
    lk_healthy && break; sleep 2
  done
  lk_healthy || die "Lakekeeper mute (docker logs lk-k3d-lakekeeper)"
  local lkip
  lkip="$(ip_on lk-k3d-lakekeeper "$K3DNET")"
  [[ "$lkip" =~ ^[0-9.]+$ ]] || die "Lakekeeper without an address on $K3DNET (docker logs lk-k3d-lakekeeper)"
  printf '%s\n' "$lkip" > "$DATA/lakekeeper-ip"
  ok "Lakekeeper http://$lkip:8181 (provider OIDC : graal-api)"

  # 5. OPA bridge (chart policies) and Trino 483 in rest mode, certificate of the k3d Trino.
  rm -rf "$DATA/opa" && mkdir -p "$DATA/opa/upstream" "$DATA/opa/graal" "$DATA/trino/catalog" "$DATA/trino-tls"
  cp -r "$REPO_ROOT/deploy/graal/files/opa-bridge/lakekeeper-v0.14.1/"{configuration.rego,lakekeeper,trino} "$DATA/opa/upstream/"
  cp "$REPO_ROOT/deploy/graal/files/opa-bridge/graal/"*.rego "$DATA/opa/graal/"
  docker rm -f lk-k3d-opa lk-k3d-trino >/dev/null 2>&1 || true
  docker run -d --name lk-k3d-opa --network "$K3DNET" --user 1000:1000 --read-only -v "$DATA/opa:/policies:ro" \
    -e "LAKEKEEPER_URL=http://$lkip:8181" -e "LAKEKEEPER_TOKEN_ENDPOINT=http://$API:8080/iceberg/oidc/token" \
    -e LAKEKEEPER_CLIENT_ID=opa-bridge -e "LAKEKEEPER_CLIENT_SECRET=${LK_OPA}" -e LAKEKEEPER_SCOPE=lakekeeper \
    -e TRINO_DEV_CATALOG_NAME=iceberg -e LAKEKEEPER_DEV_WAREHOUSE=graal -e TRINO_PROD_CATALOG_NAME=__graal_absent_prod \
    -e TRINO_DEMO_CATALOG_NAME=__graal_absent_demo -e TRINO_LAKEKEEPER_CATALOG_NAME=__graal_absent_lakekeeper \
    -e TRINO_ALLOW_UNMANAGED_CATALOGS=false \
    graal-opa:1.19.1-static run --server --addr=0.0.0.0:8182 --log-format=json --log-level=info --skip-version-check --set=decision_logs.console=true \
    --authentication=token --authorization=basic /policies >/dev/null
  # The addresses that the criterion 6 run tries (and must miss): OPA, OpenFGA's HTTP.
  sleep 1
  ip_on lk-k3d-opa "$K3DNET" > "$DATA/opa-ip"
  ip_on lk-k3d-openfga "$K3DNET" > "$DATA/openfga-ip"
  k -n graal get secret graal-trino-tls -o jsonpath='{.data.tls\.key}' | base64 -d > "$DATA/trino-tls/keystore.pem"
  k -n graal get secret graal-trino-tls -o jsonpath='{.data.tls\.crt}' | base64 -d >> "$DATA/trino-tls/keystore.pem"
  env_get TRINO_JWT_KEY > "$DATA/trino-tls/jwt.key"   # the base64 text as is, like the Secret mounted by the chart
  chmod 644 "$DATA/trino-tls/"*
  cat > "$DATA/trino/config.properties" <<'EOF'
coordinator=true
node-scheduler.include-coordinator=true
http-server.http.port=8080
discovery.uri=http://localhost:8080
http-server.https.enabled=true
http-server.https.port=8443
http-server.https.keystore.path=/etc/trino-tls/keystore.pem
query.max-memory=512MB
query.max-memory-per-node=512MB
internal-communication.shared-secret=${ENV:TRINO_SHARED_SECRET}
http-server.authentication.type=JWT
http-server.authentication.jwt.key-file=/etc/trino-tls/jwt.key
http-server.authentication.jwt.required-issuer=graal-api
http-server.authentication.jwt.required-audience=trino
http-server.authentication.allow-insecure-over-http=false
web-ui.enabled=false
EOF
  cp "$HERE/probe/trino/node.properties" "$HERE/probe/trino/jvm.config" "$HERE/probe/trino/log.properties" "$DATA/trino/"
  # Like the chart: OPA on 8182 (no port open to the runs), API restricted to the two decisions (authz.rego).
  sed "s|10.231.77.50:8181|lk-k3d-opa:8182|" "$HERE/probe/trino/access-control.properties" > "$DATA/trino/access-control.properties"
  sed -e "s|http://10.231.77.40:8181|http://$lkip:8181|" -e "s|http://10.231.77.20:18555|http://$API:8080|" \
      -e "s|http://10.231.77.10:7480|http://$rgw:7480|" "$HERE/probe/trino/catalog/iceberg.properties" > "$DATA/trino/catalog/iceberg.properties"
  docker run -d --name lk-k3d-trino --network "$K3DNET" --network-alias graal-trino --memory 2g --user 1000:1000 \
    -e "TRINO_CATALOG_CREDENTIAL=trino-catalog:${LK_TRINO}" -e "TRINO_SHARED_SECRET=$(openssl rand -hex 24)" \
    -v "$DATA/trino:/etc/trino:ro" -v "$DATA/trino-tls:/etc/trino-tls:ro" --tmpfs /tmp:exec trinodb/trino:483 >/dev/null
  for _ in $(seq 1 60); do docker exec lk-k3d-trino curl -s http://localhost:8080/v1/info 2>/dev/null | grep -q '"starting":false' && break; sleep 3; done
  ok "OPA and Trino 483 (rest, OAuth2 trino-catalog, vended credentials, OPA) ready — graal-trino:8443"
  ok "criteria: uv run --project dev/seed python dev/k3d/lakekeeper/poc-k3d.py --api http://localhost:$PORT"
}

case "${1:-}" in
  up) up ;;
  down) down ;;
  api) secrets; api_start "${2:?mode : register|rest|reverse}" ;;
  *) die "usage : $0 up|down|api register|rest|reverse" ;;
esac
