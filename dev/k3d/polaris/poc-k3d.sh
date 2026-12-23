#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Proof 2 of ADR 0087: the POC WITH graal-api, redone for Apache Polaris 1.8.0, on stack A
# (compose + k3d), WITHOUT touching the `graal` release of the shared cluster. Model: the Lakekeeper POC
# (dev/k3d/lakekeeper/poc-k3d.sh, historical, ADR 0084).
#
#   dev/lock.sh heavy 45m  -- dev/k3d/polaris/poc-k3d.sh build      # graal-api:polaris from THIS worktree
#   dev/lock.sh stack-a 30m -- dev/k3d/polaris/poc-k3d.sh up         # RGW, Polaris + its DB, graal-api (register), Trino
#   dev/lock.sh stack-a 60m -- uv run --project dev/seed python dev/k3d/polaris/poc-k3d.py --api http://localhost:8195
#   dev/lock.sh stack-a 10m -- dev/k3d/polaris/poc-k3d.sh api rest   # graal-api in another state (poc-k3d.py does it)
#   dev/lock.sh stack-a 10m -- dev/k3d/polaris/poc-k3d.sh down       # removes everything (the POC RGW stays)
#
# ┌─ WHAT RUNS, AND HOW IT IS CONFIGURED ─────────────────────────────────────────────────────────────┐
# │ Everything comes from the chart RENDERING (`helm template deploy/graal` with polaris.enabled,     │
# │ trino in rest), extracted by the Python script below — nothing is copied by hand, addresses       │
# │ aside:                                                                                            │
# │  - pl-k3d-pg      PostgreSQL 17, database `polaris` owned by the `polaris` role (NOT a            │
# │                   superuser), like the role the Zalando operator creates;                         │
# │  - bootstrap      the chart's `bootstrap` initContainer (administration tool, its script as       │
# │                   is), run TWICE: the second must say "already bootstrapped";                     │
# │  - pl-k3d-polaris the env of the chart's `polaris` container (graal.polarisEnv + external OIDC    │
# │                   only), uid 10000:10001, read-only rootfs, chart limits (1 CPU, 1 GiB);          │
# │  - pl-k3d-trino   the `graal-trino-config` ConfigMap in rest mode (graal.trinoRestCatalog,        │
# │                   `file` access, rules.json), certificate of the k3d platform's Trino (alias      │
# │                   `graal-trino`, which graal-api verifies with the CA that api-image.sh mounts);  │
# │  - graal-api      the branch IMAGE through dev/api-image.sh, port 8195, switchover flags.         │
# │ Polaris, Trino and graal-api are on the k3d cluster network: the `graal-run` runs reach           │
# │ Polaris by its name (`pl-k3d-polaris`, set in the CoreDNS NodeHosts, removed at `down`) — the     │
# │ `catalog` block that graal-api returns to the run is therefore used AS IS, with no other address. │
# └───────────────────────────────────────────────────────────────────────────────────────────────────┘
#
# Differences from the chart, intended and stated: PostgreSQL without TLS (`sslmode=disable` instead of the
# one of the chart databases); no `preflight-secrets` guard (both keys are set by this script); Trino as the
# local image `graal-rt-test/trino:483-netty4218` (same version 483 as deploy/graal, the registry not being
# reachable from the daemon that day).
set -euo pipefail
# shellcheck source=../../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../../lib/common.sh"

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DATA="$REPO_ROOT/dev/data/polaris-k3d"
PORT="${GRAAL_PL_API_PORT:-8195}"
TAG="${GRAAL_PL_API_TAG:-polaris}"
API="graal-api-local-$PORT"
K3DNET="k3d-$K3D_CLUSTER"
PLNET=graal-polaris-poc
PL_HOST_PORT="${GRAAL_PL_PORT:-18281}"        # Polaris API, from the host (127.0.0.1 only)
PL_MGMT_PORT="${GRAAL_PL_MGMT_PORT:-18282}"   # Quarkus health, from the host only
POLARIS_IMAGE="${GRAAL_POLARIS_IMAGE:-apache/polaris:1.8.0}"
ADMIN_IMAGE="${GRAAL_POLARIS_ADMIN_IMAGE:-apache/polaris-admin-tool:1.8.0}"
PG_IMAGE="${GRAAL_PL_PG_IMAGE:-postgres:17-alpine}"
TRINO_IMAGE="${GRAAL_TRINO_IMAGE:-graal-rt-test/trino:483-netty4218}"
CONTAINERS=(pl-k3d-trino pl-k3d-polaris pl-k3d-pg)
ok() { printf '%s\n' "${C_GREEN}✔${C_OFF} $*"; }
k() { kubectl --context "$K3D_CONTEXT" "$@"; }

ip_on() { docker inspect "$1" -f "{{with index .NetworkSettings.Networks \"$2\"}}{{.IPAddress}}{{end}}" 2>/dev/null; }
running() { docker ps --format '{{.Names}}' | grep -qx "$1"; }
free_port() { [ -z "$(ss -Htln "sport = :$1" 2>/dev/null)" ]; }
host_python() {
  # The probe venv (boto3, requests) if present; otherwise uv (pip works on the host).
  if [ -x "$REPO_ROOT/dev/data/catalog-alternatives/venv/bin/python" ]; then
    "$REPO_ROOT/dev/data/catalog-alternatives/venv/bin/python" -I "$@"
  else
    uv run -q --with boto3 python -I "$@"
  fi
}

# ── build: graal-api:<tag> from backend/ of THIS worktree, without starting a container ──────────────
# Why not `dev/api-image.sh --build`: it then STARTS a container on 8080 (GRAAL_API_LOCAL_PORT
# not set) with the default environment. And the workstation's Docker daemon no longer resolves the base
# pinned by digest without a registry (measured on 2026-10-23: `FROM eclipse-temurin:25-jre@sha256:bb036ed6…` →
# "context canceled" after 90 s). Fallback: the LOCAL image whose configuration has the digest of that of
# the linux/amd64 manifest of the base (read by crane, which reaches the registry from the host) — same
# bytes, verified, and a Dockerfile identical except for the FROM line, written in dev/data/polaris-k3d/.
build() {
  wait_for_lock heavy
  need docker crane python3
  mkdir -p "$DATA"
  local base df=() cfgd local_tag
  base="$(sed -n 's/^FROM \([^ ]*@sha256:[0-9a-f]\{64\}\).*/\1/p' "$REPO_ROOT/backend/Dockerfile" | head -1)"
  [ -n "$base" ] || die "pinned FROM line not found in backend/Dockerfile"
  if ! docker image inspect "$base" >/dev/null 2>&1; then
    cfgd="$(crane manifest --platform linux/amd64 "$base" | python3 -c 'import json,sys; print(json.load(sys.stdin)["config"]["digest"])')" \
      || die "crane cannot read the manifest of $base"
    docker image inspect "$cfgd" >/dev/null 2>&1 \
      || die "base $base missing from the daemon (config $cfgd): crane pull --platform linux/amd64 $base <tar> && docker load -i <tar>"
    local_tag="graal-poc-base/temurin:${cfgd:7:12}"
    docker tag "$cfgd" "$local_tag"
    sed "s|$base|$local_tag|g" "$REPO_ROOT/backend/Dockerfile" > "$DATA/Dockerfile.base-locale"
    df=(-f "$DATA/Dockerfile.base-locale")
    log "base $base resolved LOCALLY: image $cfgd (config digest of the amd64 manifest, read by crane) → $local_tag"
  fi
  log "building the jar (mvnw -T1C clean -DskipTests package)…"
  (cd "$REPO_ROOT/backend" && ./mvnw -T1C clean -DskipTests package -q)
  log "building the graal-api:$TAG image…"
  docker build -q "${df[@]}" -t "graal-api:$TAG" "$REPO_ROOT/backend" >/dev/null
  ok "graal-api:$TAG built ($(docker image inspect "graal-api:$TAG" -f '{{.Id}}' | cut -c8-19), worktree $(git -C "$REPO_ROOT" rev-parse --short HEAD)$(git -C "$REPO_ROOT" diff --quiet -- backend || echo ' + uncommitted changes'))"
}

secrets() {
  mkdir -p "$DATA"
  chmod 700 "$DATA"
  if [ ! -s "$DATA/secrets.env" ]; then
    ( umask 077
      local sk
      sk="$(openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 2>/dev/null | base64 -w0)"
      {
        echo "PL_SIGNING=${sk}"
        echo "PL_TRINO=$(openssl rand -hex 24)"
        echo "PL_PG=$(openssl rand -hex 24)"
        echo "PL_PG_ADMIN=$(openssl rand -hex 24)"
        echo "PL_TRINO_SHARED=$(openssl rand -hex 24)"
      } > "$DATA/secrets.env" )
  fi
  chmod 600 "$DATA/secrets.env"
  # shellcheck disable=SC1091
  . "$DATA/secrets.env"
  # shellcheck disable=SC1091
  . "$REPO_ROOT/dev/data/rgw-poc/keys.env"
  # The signing key as PEM, so that poc-k3d.py signs the `root` token of criterion 5 (openssl).
  ( umask 077; printf '%s' "$PL_SIGNING" | base64 -d > "$DATA/signing.pem" )
}

# ── The chart rendering, and what is extracted from it ────────────────────────────────────────────────
render() {
  local rgw="$1" vals="$DATA/values-chart.yaml"
  cat > "$vals" <<YAML
# Rendering overrides (those of dev/api-image.sh, plus Polaris and Trino in rest mode). Generated by poc-k3d.sh.
# DP-1 (2026-11-12): values.yaml no longer carries a registry; that of the local loop images.
global: { imageRegistry: registry.example.com }
domain: "graal.localhost"
hostPrefix: ""
imagePullSecrets: []
api:
  image: { repository: graal-api, tag: local, pullPolicy: IfNotPresent }
  s3: { adminType: "minio" }
lowcode:
  image: { repository: graal-lowcode, tag: local }
console:
  image: { repository: graal-console, tag: local }
llm:
  enabled: false
polaris:
  enabled: true
trino:
  enabled: true
  catalog:
    type: rest
    s3Endpoint: "http://$rgw:7480"
YAML
  helm template graal "$REPO_ROOT/deploy/graal" -n graal -f "$vals" > "$DATA/render.yaml" \
    || die "the chart rendering failed (helm template, polaris.enabled=true, trino.catalog.type=rest)"
  # Extraction: NON-secret env of Polaris (the valueFrom are replaced by this script, separately), bootstrap
  # script, Trino files. Only the ADDRESSES change (Service → container); everything is logged.
  ISS="http://$API:8080/iceberg/oidc" PLDB="jdbc:postgresql://pl-k3d-pg:5432/polaris" python3 - "$DATA" <<'PY'
import os, re, sys, yaml
data = sys.argv[1]
docs = [d for d in yaml.safe_load_all(open(os.path.join(data, "render.yaml"))) if d]
dep = next(d for d in docs if d["kind"] == "Deployment" and d["metadata"]["name"] == "graal-polaris")
cm = next(d for d in docs if d["kind"] == "ConfigMap" and d["metadata"]["name"] == "graal-trino-config")
pod = dep["spec"]["template"]["spec"]
init = {c["name"]: c for c in pod["initContainers"]}
main = next(c for c in pod["containers"] if c["name"] == "polaris")
iss, pldb = os.environ["ISS"], os.environ["PLDB"]
chart_iss = "http://graal-api-svc.graal.svc/iceberg/oidc"
chart_polaris = "http://graal-polaris.graal.svc:8181"
changes = []
def address(item_name, v):
    if item_name == "QUARKUS_DATASOURCE_JDBC_URL":
        n = re.sub(r"^jdbc:postgresql://[^/]+/polaris", pldb, v)
        n = re.sub(r"sslmode=[a-z-]+", "sslmode=disable", n)
    else:
        n = v.replace(chart_iss, iss)
    if n != v:
        changes.append(f"{item_name}: {v} → {n}")
    return n
def env_file(c, file_or_url_path):
    secrets = []
    with open(file_or_url_path, "w") as f:
        for e in c.get("env", []):
            if "value" in e:
                f.write(f"{e['name']}={address(e['name'], str(e['value']))}\n")
            else:
                secrets.append(f"{e['name']}<-{e['valueFrom']['secretKeyRef']['key']}")
    return secrets
s1 = env_file(main, os.path.join(data, "polaris.env"))
s2 = env_file(init["bootstrap"], os.path.join(data, "bootstrap.env"))
assert init["bootstrap"]["command"] == ["/usr/bin/bash", "-c"], init["bootstrap"]["command"]
open(os.path.join(data, "bootstrap.sh"), "w").write(init["bootstrap"]["args"][0])
sc = pod["securityContext"]
open(os.path.join(data, "polaris-uid"), "w").write(f"{sc['runAsUser']}:{sc['runAsGroup']}\n")
lim = main["resources"]["limits"]
open(os.path.join(data, "polaris-limits"), "w").write(f"{lim['cpu']} {lim['memory']}\n")
etc = os.path.join(data, "trino", "etc")
os.makedirs(os.path.join(etc, "catalog"), exist_ok=True)
for key_name in ("config.properties", "node.properties", "jvm.config", "log.properties", "access-control.properties", "rules.json"):
    open(os.path.join(etc, key_name), "w").write(cm["data"][key_name])
cat = cm["data"]["catalog.properties"]
n = cat.replace(chart_polaris, "http://pl-k3d-polaris:8181").replace(chart_iss, iss)
changes.append("catalog/iceberg.properties : " + ", ".join(l for l in n.splitlines() if l.startswith(("iceberg.rest-catalog.uri", "iceberg.rest-catalog.oauth2.server-uri", "s3.endpoint"))))
open(os.path.join(etc, "catalog", "iceberg.properties"), "w").write(n)
print("chart rendering: Polaris env (secrets set by the script: " + ", ".join(s1) + "); bootstrap (" + ", ".join(s2) + ")")
for c in changes:
    print("  address: " + c)
PY
}

# ── graal-api of the branch, in one of the three switchover states (ADR 0084 §5, ADR 0087 §7) ────────
#   register: jdbc catalog, shadow registration (step 2) — the periodic pass registers;
#   rest    : Polaris is primary (step 4), POC Trino — the EXPLAIN check stays active (ADR 0087 §5);
#   reverse : jdbc catalog, reverse reconciliation (rollback).
# Reconciliation every minute; its election is its own ("polaris" lock): no other
# instance of the shared database carries this code, so this graal-api is its leader.
api_start() {
  local mode="$1" rgw plip subnet gw kc s3 egress flags
  rgw="$(cat "$REPO_ROOT/dev/data/rgw-poc/k3d-ip")"
  plip="$(cat "$DATA/polaris-ip")"
  compose_load
  kc="$(cfg '.services.keycloak.environment.KC_HTTP_PORT')"
  s3="$(cfg '.services.seaweedfs.ports[0].published')"
  subnet="$(docker network inspect "$K3DNET" -f '{{(index .IPAM.Config 0).Subnet}}')"
  gw="$(host_gateway_ip "$K3DNET")"
  # That of api-image.sh (graal-api, Keycloak and S3 of the host), plus the POC RGW and Polaris, PORT 8181
  # ONLY (management port 8182 stays closed to runs, like the run NetworkPolicy in cluster).
  egress="$subnet:8080,$gw/32:$kc+$s3,$rgw/32:7480,$plip/32:8181"
  case "$mode" in
    register) flags="GRAAL_ICEBERG_CATALOG=jdbc GRAAL_ICEBERG_POLARIS_SHADOW_REGISTER=true" ;;
    rest)     flags="GRAAL_ICEBERG_CATALOG=rest GRAAL_DATAWAREHOUSE_TRINO_URL=https://graal-trino:8443" ;;
    reverse)  flags="GRAAL_ICEBERG_CATALOG=jdbc GRAAL_ICEBERG_POLARIS_REVERSE=true" ;;
    *) die "unknown graal-api mode: $mode (register|rest|reverse)" ;;
  esac
  docker image inspect "graal-api:$TAG" >/dev/null 2>&1 || die "image graal-api:$TAG missing (dev/lock.sh heavy 45m -- $0 build)"
  GRAAL_API_LOCAL_PORT="$PORT" GRAAL_API_EXTRA_ENV="$flags \
GRAAL_ICEBERG_POLARIS_URL=http://pl-k3d-polaris:8181 \
GRAAL_ICEBERG_POLARIS_CATALOG=graal \
GRAAL_ICEBERG_POLARIS_REALM=POLARIS \
GRAAL_ICEBERG_POLARIS_RECONCILE_INTERVAL=PT1M \
GRAAL_ICEBERG_OIDC_ISSUER=http://$API:8080/iceberg/oidc \
GRAAL_ICEBERG_CATALOG_SIGNING_KEY=${PL_SIGNING} \
GRAAL_ICEBERG_TRINO_CLIENT_SECRET=${PL_TRINO} \
GRAAL_ICEBERG_POLARIS_STORAGE_BUCKET=graal-iceberg \
GRAAL_ICEBERG_POLARIS_STORAGE_ENDPOINT=http://$rgw:7480 \
GRAAL_ICEBERG_POLARIS_STORAGE_STS_ENDPOINT=http://$rgw:7480 \
GRAAL_ICEBERG_POLARIS_STORAGE_REGION=us-east-1 \
GRAAL_ICEBERG_POLARIS_STORAGE_STS_ROLE_ARN=arn:aws:iam:::role/graal-iceberg-tenant \
GRAAL_ICEBERG_POLARIS_S3_ACCESS_KEY=${POC_S3_ACCESS_KEY} \
GRAAL_ICEBERG_POLARIS_S3_SECRET_KEY=${POC_S3_SECRET_KEY} \
GRAAL_RUN_NETWORK_POLICY_EGRESS_CIDRS=$egress" "$REPO_ROOT/dev/api-image.sh" --tag "$TAG"
  for _ in $(seq 1 90); do curl -sf "http://127.0.0.1:$PORT/iceberg/oidc/.well-known/openid-configuration" >/dev/null && break; sleep 2; done
  curl -sf "http://127.0.0.1:$PORT/iceberg/oidc/.well-known/openid-configuration" >/dev/null || die "OIDC issuer of graal-api silent (docker logs $API)"
  printf '%s\n' "$mode" > "$DATA/mode-api"
  ok "graal-api:$TAG ($mode) on 127.0.0.1:$PORT, issuer http://$API:8080/iceberg/oidc, run egress $egress"
}

# CoreDNS NodeHosts (k3d): `pl-k3d-polaris` → its IP on the cluster network, as api-image.sh does
# for graal-api. Removed at `down`.
coredns_host() {
  local ip="$1" item_name=pl-k3d-polaris hosts
  hosts="$(k -n kube-system get cm coredns -o jsonpath='{.data.NodeHosts}')"
  if [ -n "$ip" ]; then
    grep -qxF "$ip $item_name" <<<"$hosts" && return 0
    hosts="$(grep -vE " $item_name\$" <<<"$hosts"; printf '%s %s' "$ip" "$item_name")"
  else
    grep -qE " $item_name\$" <<<"$hosts" || return 0
    hosts="$(grep -vE " $item_name\$" <<<"$hosts")"
  fi
  k -n kube-system patch cm coredns --type merge -p "$(jq -n --arg v "$hosts" '{data:{NodeHosts:$v}}')" >/dev/null
  log "k3d CoreDNS: ${ip:-(removed)} $item_name"
}

# The runtime images of the criterion 4 run (toolbox of the `pull-secrets-and-files` init, python), as the
# chart renders them: `harbor…/<image>:<commit>@sha256:…`. The k3d node does not resolve Harbor that day
# (measured on 2026-10-23: "lookup registry.example.com: Try again", ImagePullBackOff, run stopped by its
# timeout), and an image imported by `k3d image import` loses its manifest digest. Hence: crane (from the
# host, which reaches Harbor) into an OCI layout, then `ctr images import --digests` in the node — the SAME
# bytes, under the same digest.
runtime_images() {
  local var ref item_name file_path node="k3d-$K3D_CLUSTER-server-0"
  for var in GRAAL_RUNTIME_IMAGE_TOOLBOX GRAAL_RUNTIME_IMAGE_PYTHON; do
    ref="$(python3 -c 'import sys, yaml
for d in yaml.safe_load_all(open(sys.argv[1])):
    if d and d["kind"] == "ConfigMap" and d["metadata"]["name"].endswith("api-config"):
        print(d["data"][sys.argv[2]])' "$DATA/render.yaml" "$var")"
    [[ "$ref" == *@sha256:* ]] || continue
    if docker exec "$node" ctr -n k8s.io images ls -q 2>/dev/null | grep -qxF "${ref%%:*}@${ref##*@}"; then
      log "runtime image already in the node (by digest): $ref"; continue
    fi
    need crane
    item_name="$(basename "${ref%%:*}")"
    file_path="$DATA/images/oci-$item_name.tar"
    mkdir -p "$DATA/images/oci-$item_name"
    crane pull --platform linux/amd64 --format oci "$ref" "$DATA/images/oci-$item_name" || die "crane pull $ref"
    tar -C "$DATA/images/oci-$item_name" -cf "$file_path" .
    docker cp "$file_path" "$node:/tmp/oci-$item_name.tar"
    docker exec "$node" ctr -n k8s.io images import --digests --base-name "${ref%%:*}" "/tmp/oci-$item_name.tar" >/dev/null
    docker exec "$node" rm -f "/tmp/oci-$item_name.tar"
    rm -f "$file_path"
    docker exec "$node" ctr -n k8s.io images ls -q | grep -qxF "${ref%%:*}@${ref##*@}" \
      || die "image $ref imported but not found by digest in the node"
    ok "runtime image imported into the k3d node by digest: $ref"
  done
}

# `host.k3d.internal` (S3 and Keycloak of the compose stack, seen from the pods) in the CoreDNS NodeHosts must be
# the host-gateway IP under Docker Desktop (lib/common.sh, host_gateway_ip) — the one the node has in its
# /etc/hosts and that the run egress allows. Measured on 2026-10-23: CoreDNS gave it as 192.168.48.1 (the
# gateway, which does not relay published ports), the run could not reach S3 ("Could not connect to the endpoint
# URL: http://host.k3d.internal:8333/energie-demo-libraries"), and dev/k3d/up.sh only checks the PRESENCE of
# the entry. Fixed for the duration of the POC; the original line is restored at `down` (stack A left as found).
k3d_host() {
  local gw hosts line
  hosts="$(k -n kube-system get cm coredns -o jsonpath='{.data.NodeHosts}')"
  line="$(grep -E ' host\.k3d\.internal$' <<<"$hosts" | head -1)"
  if [ "${1:-}" = restaure ]; then
    [ -s "$DATA/coredns-host-k3d.origin" ] || return 0
    hosts="$(grep -vE ' host\.k3d\.internal$' <<<"$hosts"; cat "$DATA/coredns-host-k3d.origin")"
    k -n kube-system patch cm coredns --type merge -p "$(jq -n --arg v "$hosts" '{data:{NodeHosts:$v}}')" >/dev/null
    log "k3d CoreDNS: original line restored ($(cat "$DATA/coredns-host-k3d.origin"))"
    rm -f "$DATA/coredns-host-k3d.origin"
    return 0
  fi
  gw="$(host_gateway_ip "$K3DNET")"
  [ "$line" = "$gw host.k3d.internal" ] && return 0
  [ -s "$DATA/coredns-host-k3d.origin" ] || printf '%s\n' "$line" > "$DATA/coredns-host-k3d.origin"
  hosts="$(grep -vE ' host\.k3d\.internal$' <<<"$hosts"; printf '%s host.k3d.internal' "$gw")"
  k -n kube-system patch cm coredns --type merge -p "$(jq -n --arg v "$hosts" '{data:{NodeHosts:$v}}')" >/dev/null
  warn "k3d CoreDNS: '${line:-(missing)}' → '$gw host.k3d.internal' for the duration of the POC (restored at down)"
}

up() {
  wait_for_lock stack-a
  need docker openssl kubectl curl helm python3 jq ss
  local img
  for img in "graal-api:$TAG" "$POLARIS_IMAGE" "$ADMIN_IMAGE" "$PG_IMAGE" "$TRINO_IMAGE"; do
    docker image inspect "$img" >/dev/null 2>&1 || die "image $img missing from the daemon (graal-api: $0 build; the others: crane pull --platform linux/amd64 <img> <tar> && docker load -i <tar>)"
  done
  docker network inspect "$K3DNET" >/dev/null 2>&1 || die "network $K3DNET missing: k3d cluster not created (dev/k3d/up.sh)"
  k -n graal get secret graal-trino-tls >/dev/null 2>&1 || die "Secret graal-trino-tls missing from the graal namespace (Trino of the k3d platform)"
  running pl-k3d-polaris || { free_port "$PL_HOST_PORT" && free_port "$PL_MGMT_PORT"; } || die "port $PL_HOST_PORT or $PL_MGMT_PORT in use (GRAAL_PL_PORT, GRAAL_PL_MGMT_PORT)"
  running "$API" || free_port "$PORT" || die "port $PORT in use (GRAAL_PL_API_PORT)"

  "$REPO_ROOT/dev/k3d/lakekeeper/rgw.sh" --k3d
  secrets
  local rgw
  rgw="$(cat "$REPO_ROOT/dev/data/rgw-poc/k3d-ip")"
  render "$rgw"
  runtime_images
  k3d_host

  # 1. The tables of stack A, copied KEY FOR KEY from SeaweedFS to the RGW: the metadata_location
  #    of the JDBC catalog (s3://graal-iceberg/…) then designate the same objects on both.
  host_python "$REPO_ROOT/dev/k3d/lakekeeper/mirror-bucket.py" \
    --source "http://127.0.0.1:$(setting GRAAL_S3_PORT 8333)" --source-key "$(setting S3_ACCESS_KEY "$(setting S3_ACCESS_KEY_ID graal-dev)")" \
    --source-secret "$(setting S3_SECRET_KEY "$(setting S3_SECRET_ACCESS_KEY graal-dev-secret)")" \
    --target http://127.0.0.1:7480 --bucket graal-iceberg --count-file "$DATA/objects-before"

  # 2. The Polaris database: `polaris` role, NOT a superuser, owner of the `polaris` database (hence of the
  #    `public` schema, pg_database_owner since PostgreSQL 15) — what the Zalando operator sets up.
  docker network inspect "$PLNET" >/dev/null 2>&1 || docker network create "$PLNET" >/dev/null
  ( umask 077; printf 'POSTGRES_PASSWORD=%s\n' "$PL_PG_ADMIN" > "$DATA/pg.env" )
  if ! running pl-k3d-pg; then
    docker rm -f -v pl-k3d-pg >/dev/null 2>&1 || true
    docker run -d --name pl-k3d-pg --network "$PLNET" --env-file "$DATA/pg.env" --memory 512m "$PG_IMAGE" >/dev/null
  fi
  for _ in $(seq 1 30); do docker exec pl-k3d-pg pg_isready -h 127.0.0.1 -U postgres >/dev/null 2>&1 && break; sleep 1; done
  docker exec -i pl-k3d-pg psql -q -v ON_ERROR_STOP=1 -U postgres -h 127.0.0.1 -v pw="$PL_PG" >/dev/null <<'SQL'
SELECT format('CREATE ROLE polaris LOGIN PASSWORD %L', :'pw') WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'polaris') \gexec
SELECT 'CREATE DATABASE polaris OWNER polaris' WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = 'polaris') \gexec
SQL
  ok "PostgreSQL $(docker exec pl-k3d-pg postgres --version | awk '{print $3}'): database polaris, role polaris (superuser: $(docker exec pl-k3d-pg psql -At -U postgres -h 127.0.0.1 -c "select rolsuper from pg_roles where rolname='polaris'"))"

  # 3. The credentials the chart reads from Secrets (Zalando, graal-app-secrets), set here.
  ( umask 077; {
      echo "QUARKUS_DATASOURCE_USERNAME=polaris"
      echo "QUARKUS_DATASOURCE_PASSWORD=${PL_PG}"
      echo "AWS_ACCESS_KEY_ID=${POC_S3_ACCESS_KEY}"
      echo "AWS_SECRET_ACCESS_KEY=${POC_S3_SECRET_KEY}"
    } > "$DATA/polaris-secrets.env"
    grep '^QUARKUS_DATASOURCE_' "$DATA/polaris-secrets.env" > "$DATA/bootstrap-secrets.env" )
  local uid lim_cpu lim_mem
  uid="$(cat "$DATA/polaris-uid")"
  read -r lim_cpu lim_mem < "$DATA/polaris-limits"
  lim_mem="${lim_mem/Gi/g}"; lim_mem="${lim_mem/Mi/m}"

  # 4. The bootstrap: the script of the `bootstrap` initContainer, as rendered, twice (idempotence).
  local pass_name output
  : > "$DATA/bootstrap.log"
  for pass_name in 1 2; do
    output="$(docker run --rm --network "$PLNET" --user "$uid" --read-only --tmpfs /tmp:size=16m \
      --env-file "$DATA/bootstrap.env" --env-file "$DATA/bootstrap-secrets.env" --memory "$lim_mem" --cpus "$lim_cpu" \
      --entrypoint /usr/bin/bash "$ADMIN_IMAGE" -c "$(cat "$DATA/bootstrap.sh")" 2>&1)" || { printf '%s\n' "$output" | tail -20 >&2; die "bootstrap $pass_name failed"; }
    # The root secret, generated then thrown away, must appear NOWHERE in the output (the chart passes it via -f).
    printf '%s\n' "$output" | grep -aiE 'bootstrap|realm' | grep -avE 'client-secret|POLARIS,root,' | tail -3 | sed "s/^/bootstrap $pass_name: /" | tee -a "$DATA/bootstrap.log"
    printf '%s\n' "$output" | grep -aqE 'POLARIS,root,|client-secret' && die "bootstrap $pass_name: the output carries the root secret"
  done

  # 5. Polaris: the env of the chart container, POC addresses. Created, attached to the k3d network, then started.
  if ! running pl-k3d-polaris; then
    docker rm -f -v pl-k3d-polaris >/dev/null 2>&1 || true
    docker create --name pl-k3d-polaris --network "$PLNET" --user "$uid" --read-only --tmpfs /tmp:size=64m \
      --memory "$lim_mem" --cpus "$lim_cpu" -p "127.0.0.1:$PL_HOST_PORT:8181" -p "127.0.0.1:$PL_MGMT_PORT:8182" \
      --env-file "$DATA/polaris.env" --env-file "$DATA/polaris-secrets.env" "$POLARIS_IMAGE" >/dev/null
    docker network connect "$K3DNET" pl-k3d-polaris
    docker start pl-k3d-polaris >/dev/null
  fi
  local i code=000
  for i in $(seq 1 60); do
    code="$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$PL_MGMT_PORT/q/health/ready" || true)"
    [ "$code" = 200 ] && break; sleep 2
  done
  [ "$code" = 200 ] || { docker logs --tail 40 pl-k3d-polaris >&2; die "Polaris not ready (/q/health/ready = $code)"; }
  local plip
  plip="$(ip_on pl-k3d-polaris "$K3DNET")"
  [[ "$plip" =~ ^[0-9.]+$ ]] || die "Polaris has no address on $K3DNET"
  printf '%s\n' "$plip" > "$DATA/polaris-ip"
  coredns_host "$plip"
  ok "Polaris $(docker logs pl-k3d-polaris 2>&1 | grep -aoE 'polaris-server [0-9][^ ]* on JVM \(powered by Quarkus [0-9.]+\) started in [0-9.]+s' | tail -1) http://$plip:8181 (k3d), 127.0.0.1:$PL_HOST_PORT (host); ready (/q/health/ready) in $((i * 2)) s at most"

  # 6. graal-api of the branch, in `register` mode (step 2: shadow registration, Trino on JDBC).
  api_start register

  # 7. Trino 483 in rest mode: the chart ConfigMap, the keystore of the k3d Trino, the graal-api JWT key.
  mkdir -p "$DATA/trino/tls" "$DATA/trino/secrets"
  ( umask 077
    k -n graal get secret graal-trino-tls -o jsonpath='{.data.tls\.key}' | base64 -d > "$DATA/trino/tls/keystore.pem"
    k -n graal get secret graal-trino-tls -o jsonpath='{.data.tls\.crt}' | base64 -d >> "$DATA/trino/tls/keystore.pem"
    env_get TRINO_JWT_KEY > "$DATA/trino/secrets/jwt.key"   # the text as is, like the Secret key mounted by the chart
    { echo "TRINO_SHARED_SECRET=${PL_TRINO_SHARED}"; echo "TRINO_CATALOG_CREDENTIAL=trino-catalog:${PL_TRINO}"; } > "$DATA/trino.env" )
  [ -s "$DATA/trino/secrets/jwt.key" ] || die "TRINO_JWT_KEY missing from dev/.env (key that graal-api signs with for Trino)"
  docker rm -f -v pl-k3d-trino >/dev/null 2>&1 || true
  docker run -d --name pl-k3d-trino --network "$K3DNET" --network-alias graal-trino --memory 2g --cpus 1 --user 1000:1000 \
    --read-only --tmpfs /tmp:exec --tmpfs /data/trino:uid=1000,gid=1000,mode=0750 --env-file "$DATA/trino.env" \
    -v "$DATA/trino/etc:/etc/trino:ro" -v "$DATA/trino/tls:/etc/trino-tls:ro" -v "$DATA/trino/secrets:/etc/trino-secrets:ro" \
    "$TRINO_IMAGE" >/dev/null
  for _ in $(seq 1 60); do docker exec pl-k3d-trino curl -s http://localhost:8080/v1/info 2>/dev/null | grep -q '"starting":false' && break; sleep 3; done
  docker exec pl-k3d-trino curl -s http://localhost:8080/v1/info 2>/dev/null | grep -q '"starting":false' \
    || { docker logs --tail 40 pl-k3d-trino >&2; die "POC Trino not started"; }
  ok "Trino $(docker exec pl-k3d-trino curl -s http://localhost:8080/v1/info | jq -r .nodeVersion.version) (rest on Polaris, OAuth2 trino-catalog, vended credentials) — graal-trino:8443"
  ok "criteria: dev/lock.sh stack-a 60m -- uv run --project dev/seed python dev/k3d/polaris/poc-k3d.py --api http://localhost:$PORT"
}

down() {
  docker rm -f -v "${CONTAINERS[@]}" >/dev/null 2>&1 || true
  docker network rm "$PLNET" >/dev/null 2>&1 || true
  GRAAL_API_LOCAL_PORT="$PORT" "$REPO_ROOT/dev/api-image.sh" --stop || true
  # The rows that the reverse reconciliation of criterion 6 may have written in the k3d JDBC (they point to the
  # POC RGW), removed with graal-api STOPPED: in reverse mode, every pass would put them back.
  k -n graal exec graal-postgres-cluster-0 -- psql -U postgres -d iceberg -Atc \
    "delete from iceberg_tables where table_namespace = 't_energie_demo' and table_name in ('preuve_polaris_run', 'vol_polaris_run', 'vol_polaris_register')" \
    | sed 's/^/k3d JDBC: /' >&2 || warn "k3d JDBC: POC rows not removed"
  coredns_host "" || warn "CoreDNS: pl-k3d-polaris entry not removed"
  k3d_host restaure || warn "CoreDNS: original host.k3d.internal line not restored ($DATA/coredns-host-k3d.origin)"
  rm -f "$DATA/signing.pem" "$DATA/polaris-secrets.env" "$DATA/bootstrap-secrets.env" "$DATA/pg.env" "$DATA/trino.env" \
        "$DATA/trino/tls/keystore.pem" "$DATA/trino/secrets/jwt.key" "$DATA/mode-api"
  ok "Polaris POC removed: containers, database, network $PLNET, CoreDNS entry (POC RGW and $DATA/secrets.env intact)"
}

case "${1:-}" in
  build) build ;;
  up) up ;;
  down) down ;;
  api) secrets; api_start "${2:?mode : register|rest|reverse}" ;;
  *) die "usage : $0 build|up|down|api register|rest|reverse" ;;
esac
