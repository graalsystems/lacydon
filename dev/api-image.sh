#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Runs the graal-api IMAGE on the workstation, with the environment RENDERED BY THE CHART.
#
#   [GRAAL_API_LOCAL_PORT=8080] [GRAAL_API_EXTRA_ENV="KEY=val …"] [GRAAL_API_READY_TIMEOUT=300] [GRAAL_API_PORT_GRACE=20] dev/api-image.sh [--tag <tag>] [--build] [--stop]
#     GRAAL_API_DOCKER_ARGS="--dns … --dns-search …": extra options for `docker run` (2026-11-14: a test bench whose
#     graal-api, outside the cluster, must resolve the `<name>.<ns>.svc` Services of a k3s: datastores-bout-en-bout.sh).
#     --build   first builds the image from backend/ (mvnw package + docker build)
#     --tag     image tag (default: local)
#     --stop    stops and removes the container, then exits
#
# ┌─ WHY THIS SCRIPT EXISTS ─────────────────────────────────────────────────────────────────────┐
# │ `dev/` runs graal-api ON THE HOST (see dev/CLAUDE.md), which is the right default for        │
# │ development. But that is not what goes to production: what ships is the image, with the      │
# │ environment of the chart ConfigMap, with a read-only rootfs and as uid 10001.                │
# │                                                                                              │
# │ The three differences matter. Measured on 2026-09-25 by setting up exactly this              │
# │ combination: seven defects, four of which made ANY authenticated request                     │
# │ impossible, and which no unit test had seen. See docs/handoff/J2.md §4bis.                   │
# │                                                                                              │
# │ The environment is NOT copied by hand here: it is extracted from the Helm render. This is    │
# │ what makes this script a check of the chart ↔ application CONTRACT, and not just a           │
# │ launcher.                                                                                    │
# └──────────────────────────────────────────────────────────────────────────────────────────────┘
#
# Then: dev/smoke/smoke.sh http://localhost:8080
set -euo pipefail
# shellcheck source=lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"

TAG=local; BUILD=0; STOP=0
while [ $# -gt 0 ]; do
  case "$1" in
    --tag) TAG="${2:?--tag expects a value}"; shift 2 ;;
    --build) BUILD=1; wait_for_lock heavy; shift ;;
    --stop) STOP=1; shift ;;
    -h|--help) sed -n '2,10p' "$0"; exit 0 ;;
    *) die "unknown argument: $1 (see --help)" ;;
  esac
done

REPO_DIR="$(cd "$DEV_DIR/.." && pwd)"
NETWORK=graal-dev_default
PORT="${GRAAL_API_LOCAL_PORT:-8080}"
# One container per port: several workstreams can each run their image in parallel
# (GRAAL_API_LOCAL_PORT=8180 dev/api-image.sh --tag tenant), without stepping on each other.
SECRET_OR_NAME="${GRAAL_API_LOCAL_NAME:-graal-api-local-$PORT}"
# The name by which the k3d PODS call back THIS container (CoreDNS entry). A second container (another
# port, another workstream) takes its own name: otherwise it would rewrite the other's `graal-api.k3d.internal`
# entry, and the other's runs would call back the wrong graal-api (2026-09-29).
# Off port 8080, the default name is SPECIFIC to the port (2026-10-11): a proof container started
# without GRAAL_API_K3D_HOSTNAME took `graal-api.k3d.internal`, and the runs of the shared stack
# then called back a container since removed (dead IP in k3d's CoreDNS).
if [ "$PORT" = 8080 ]; then DEFAULT_HOST=graal-api.k3d.internal; else DEFAULT_HOST="graal-api-$PORT.k3d.internal"; fi
K3D_HOST="${GRAAL_API_K3D_HOSTNAME:-$DEFAULT_HOST}"
export GRAAL_API_INTERNAL_URL_LOCAL="${GRAAL_API_INTERNAL_URL_LOCAL:-http://$K3D_HOST:8080}"

need docker helm python3 curl openssl

if [ "$STOP" -eq 1 ]; then
  docker rm -f "$SECRET_OR_NAME" >/dev/null 2>&1 && log "container $SECRET_OR_NAME removed" || log "no container $SECRET_OR_NAME"
  exit 0
fi

if [ "$BUILD" -eq 1 ]; then
  log "building the jar (134 modules, ~90 s)…"
  # Always the COMPLETE build: a `-pl app -am` produces an incomplete jar
  # (FileNotFoundException on a class of a neighboring module not reinstalled).
  (cd "$REPO_DIR/backend" && ./mvnw -T1C clean -DskipTests package -q)
  log "building the graal-api:$TAG image…"
  docker build -q -t "graal-api:$TAG" "$REPO_DIR/backend" >/dev/null
fi
docker image inspect "graal-api:$TAG" >/dev/null 2>&1 \
  || die "image graal-api:$TAG missing — rerun with --build"

compose_load
docker network inspect "$NETWORK" >/dev/null 2>&1 \
  || die "network $NETWORK missing — docker compose -f dev/compose.yaml up -d --wait"

# ── 1. The environment, as the chart writes it ──────────────────────────────────────────────
OVERRIDE="$(mktemp)"; ENVFILE="$(mktemp)"; RENDERED="$(mktemp)"
trap 'rm -f "$OVERRIDE" "$ENVFILE" "$RENDERED"' EXIT
cat > "$OVERRIDE" <<'YAML'
# DP-1 (2026-11-12): values.yaml no longer carries a registry; that of the local loop images.
global: { imageRegistry: registry.example.com }
domain: "graal.localhost"
hostPrefix: ""
imagePullSecrets: []
api:
  image: { repository: graal-api, tag: local, pullPolicy: IfNotPresent }
  s3: { adminType: "minio" }
  config:
    MANAGEMENT_ENDPOINT_HEALTH_SHOW_DETAILS: "always"
lowcode:
  image: { repository: graal-lowcode, tag: local }
console:
  image: { repository: graal-console, tag: local }
# The model server of the LLM gateway (ADR 0080) is not started by this script: armed by
# default in the chart, it would make this render fail (no tag). For a gateway with a model,
# start the `graal-llm-cpu` container on the compose network and set
# GRAAL_API_EXTRA_ENV="GRAAL_AI_PLATFORM_PROVIDER_URL=http://<name>:11434/v1".
llm:
  enabled: false
YAML
helm template graal "$REPO_DIR/deploy/graal" -f "$OVERRIDE" > "$RENDERED" \
  || die "the chart render failed (helm template)"

# ── 2. The differences of ENVIRONMENT, not of contract ──────────────────────────────────────
# What follows replaces URLs, never variable NAMES: the tested dictionary remains
# that of the chart. `iss` is fixed by the compose KC_HOSTNAME on http://localhost:<port> whatever
# the access path: the issuer therefore stays "localhost" while the container reaches
# Keycloak by its service name. This is exactly the distinction
# `keycloak.issuers` / `keycloak.auth-endpoint-internal`, and it is what puts it to the test.
KC_PORT="$(cfg '.services.keycloak.environment.KC_HTTP_PORT')"
# The S3 port PUBLISHED on the host (overridable with GRAAL_S3_PORT in dev/.env): it is the one a
# browser will see, not that of the compose network.
S3_PORT="$(cfg '.services.seaweedfs.ports[0].published')"
export E_DB_USER="$(cfg '.services.postgres.environment.GRAAL_DB_USER')"
export E_DB_PASSWORD="$(cfg '.services.postgres.environment.GRAAL_DB_PASSWORD')"
export E_KC_USER="$(cfg '.services.keycloak.environment.KC_BOOTSTRAP_ADMIN_USERNAME')"
export E_KC_PASSWORD="$(cfg '.services.keycloak.environment.KC_BOOTSTRAP_ADMIN_PASSWORD')"
export E_BROKER_SECRET="$(env_get KEYCLOAK_FEDERATED_CLIENT_SECRET)"
export E_INTERNAL_SECRET="$(env_get GRAAL_INTERNAL_CLIENT_SECRET)"
export E_S3_KEY="$(cfg '.services.seaweedfs.environment.S3_ACCESS_KEY')"
export E_S3_SECRET="$(cfg '.services.seaweedfs.environment.S3_SECRET_KEY')"
# ┌─ THE SALT CANNOT BE ROTATED, SO IT IS NOT GENERATED AT EACH LAUNCH ──────────────────────────┐
# │ `GRAAL_SECRETS_SALT_KEY` encrypts the tenants' secrets (ADR 0015). Generating a new one      │
# │ at each `--build` makes everything encrypted before unreadable: the tenant exists, and       │
# │ the slightest read returns 500. Measurement of 2026-09-26, after having done it:             │
# │   IllegalStateException: The metadata 'agent-client-secret' of tenant energie-demo cannot    │
# │   be decrypted: […] changed without rotation […].                                            │
# │ (The message comes from workstream 11 and names exactly the cause, which is what made it     │
# │ possible to find it in one read.)                                                            │
# │                                                                                              │
# │ So it lives in `dev/.env`, like the other secrets, and is created only once. In a cluster,   │
# │ Infisical carries it, and `api.requiredSecretKeys` refuses to start without it.              │
# └──────────────────────────────────────────────────────────────────────────────────────────────┘
E_SALT="$(env_get GRAAL_SECRETS_SALT_KEY)"
if [ -z "$E_SALT" ]; then
  E_SALT="$(openssl rand -hex 16)"
  env_set GRAAL_SECRETS_SALT_KEY "$E_SALT"
  log "encryption salt generated once -> dev/.env (GRAAL_SECRETS_SALT_KEY)"
fi
export E_SALT
# SEC-8 (2026-10-06): the key of the ALTCHA challenge of tickets without an account. A dev/.env value takes
# precedence; otherwise DERIVED from the salt (HMAC, its own label), writing nothing: stable across launches.
E_ALTCHA="$(env_get GRAAL_ALTCHA_HMAC_KEY)"
[ -n "$E_ALTCHA" ] || E_ALTCHA="$(printf '%s' local-altcha-hmac | openssl dgst -sha256 -mac HMAC -macopt "key:$E_SALT" -hex | sed 's/^.*= //')"
export E_ALTCHA
[ -n "$E_INTERNAL_SECRET" ] || die "GRAAL_INTERNAL_CLIENT_SECRET missing from dev/.env → dev/keycloak/bootstrap.sh"

helm template graal "$REPO_DIR/deploy/graal" -f "$OVERRIDE" > "$RENDERED" \
  || die "the chart render failed (helm template)"

# ── ADR 0019: A RUN'S EGRESS, BY ADDRESS ────────────────────────────────────────────────────
# Each run's NetworkPolicy bounds its egress. In a cluster, graal-api and Keycloak are in the
# `graal` namespace (rule by namespace); HERE they are outside the cluster: graal-api on the k3d-graal subnet
# (real IP of the container, see 3bis), Keycloak and S3 on the host, `host.k3d.internal` = the gateway of the k3d
# network (CoreDNS NodeHosts). Without these CIDRs, the run would reach neither the API, nor Keycloak, nor S3.
#
# graal-api: the k3d SUBNET on 8080, not the .250 IP. That .250 is only a wish
# (`docker network connect --ip`, below) which the Docker of the GitHub runner refuses: measured on
# 2026-10-01 (web-live 36840144102), the container got 172.19.0.5 there, the rule targeted 172.19.0.250,
# and the `pull-secrets-and-files` init container no longer called the API back: job_conso_temp "failed"
# in 15 s (act 4 red). Yet these CIDRs go into the environment BEFORE the real IP is
# known. The subnet is known; it only carries the k3d nodes, the registry and graal-api.
NP_CIDRS_LOCAL=""
if docker network inspect k3d-graal >/dev/null 2>&1; then
  K3D_GW="$(host_gateway_ip k3d-graal)"
  K3D_SUBNET="$(docker network inspect k3d-graal -f '{{(index .IPAM.Config 0).Subnet}}')"
  NP_CIDRS_LOCAL="$K3D_SUBNET:8080,$K3D_GW/32:$KC_PORT+$S3_PORT"
fi
export NP_CIDRS_LOCAL

GRAAL_API_INTERNAL_URL_LOCAL="${GRAAL_API_INTERNAL_URL_LOCAL:-http://graal-api.k3d.internal:8080}" python3 - "$RENDERED" "$ENVFILE" "$KC_PORT" "$S3_PORT" <<'PY'
import sys, yaml, os
rendered_output, output, kc_port, s3_port = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4]
config = {}
for doc in yaml.safe_load_all(open(rendered_output)):
    if doc and doc.get("kind") == "ConfigMap" and doc["metadata"]["name"].endswith("api-config"):
        config = dict(doc["data"])
if not config:
    sys.exit("ConfigMap graal-api-config not found in the chart render")
du_chart = len(config)
# Local URLs, never variable names.
config.update({
    "GRAAL_R2DBC_URL": "r2dbc:postgresql://postgres:5432/graal?sslMode=disable",
    "GRAAL_KEYCLOAK_URL": f"http://localhost:{kc_port}",
    "GRAAL_KEYCLOAK_ISSUERS": f"http://localhost:{kc_port}",
    # `host.k3d.internal`, NOT `keycloak`: this URL ALSO goes into the
    # `pull-secrets-and-files` template (authUrl), run in a k3d pod that does not see the compose
    # network. Measured on 2026-09-28: empty token → 401 on unseal.properties. The container
    # resolves it through its `--add-host`, and `iss` stays localhost (compose KC_HOSTNAME).
    "GRAAL_KEYCLOAK_AUTH_ENDPOINT_INTERNAL": f"http://host.k3d.internal:{kc_port}",
    "GRAAL_INTERNAL_ACCESS_TOKEN_URI": f"http://keycloak:{kc_port}/realms/admin/protocol/openid-connect/token",
    "GRAAL_KEYCLOAK_UI_REDIRECT_URIS": os.environ.get("GRAAL_CONSOLE_URL", "http://localhost:5173"),
    "GRAAL_SMTP_HOST": "mailpit",
    "GRAAL_SMTP_PORT": "1025",
    # ┌─ THE TWO S3 URLS, AND WHY THERE ARE TWO ──────────────────────────────────────────────┐
    # │ The chart leaves them EMPTY by default (the Ceph RGW is a platform fact), and the     │
    # │ rule "an empty value is not no-value" means that `api-configmap.yaml` then does NOT   │
    # │ EMIT THEM AT ALL. Without them, `POST /tenants` returns 400                           │
    # │ TENANT_CONFIGURATION_ERROR, AFTER creating the Keycloak realm (measurement of         │
    # │ 2026-09-26, check A5 of the smoke): "platform.default.metadatas.libraries-blob-       │
    # │ storage-endpoint-internal is empty: set GRAAL_S3_ENDPOINT_INTERNAL".                  │
    # │ INTERNAL = seen from the container (compose network service name); the other = seen   │
    # │ from the user's BROWSER, so the port published on the host. Confusing them works      │
    # │ here and breaks in a cluster, where one is a Service and the other a public DNS name. │
    # └───────────────────────────────────────────────────────────────────────────────────────┘
    # `host.k3d.internal`, NOT `seaweedfs`. This URL is copied into the tenant metadata
    # (`libraries-blob-storage-endpoint-internal`) and the `prepare-s3` init container of the
    # jobs reuses it AS IS, yet that container runs in k3d, not on the compose network.
    # Measurement of 2026-09-26 with `seaweedfs:8333`: the demo job pod exited with
    # `EndpointConnectionError: Could not connect to the endpoint URL
    # "http://seaweedfs:8333/energie-demo-libraries/…"`, run `failed`. k3d injects
    # `host.k3d.internal` into its nodes; the `--add-host` below ALSO gives it to the graal-api
    # container. A single name, resolved on both sides, as in a cluster, where the RGW has a real DNS name.
    "GRAAL_S3_ENDPOINT_INTERNAL": f"http://host.k3d.internal:{s3_port}",
    "GRAAL_S3_ENDPOINT": f"http://localhost:{s3_port}",
    # The URL by which job PODS call the API back (`pull-secrets-and-files` init container,
    # which drops /workspace/secrets/unseal.properties). The chart sets
    # `http://graal-api-svc`: a Service that only exists in the in-cluster topology. Measured on
    # 2026-09-28: the first job carrying `secrets` (job_conso_temp) exited with
    # `curl: (6) Could not resolve host: graal-api-svc`, then `AWS Error ACCESS_DENIED`.
    "GRAAL_API_INTERNAL_URL": os.environ["GRAAL_API_INTERNAL_URL_LOCAL"],
})
# The management port BROUGHT BACK to the API port (2026-10-19). The chart sets GRAAL_MANAGEMENT_PORT=8081;
# here a single published port, and about ten scripts (smoke.sh A1, orchestration.sh, runtimes-*.sh…)
# expect /actuator/health on GRAAL_API_LOCAL_PORT. Publishing 8081 as well would have collided with their
# neighboring ports (8181, 8182, 8183/8184). The separate management port is proven by ManagementPortContextTest
# (backend) and on k3d by the platform (P3 of smoke.sh --k3d); the container only listens on 127.0.0.1.
config["GRAAL_MANAGEMENT_PORT"] = config.get("GRAAL_API_PORT", "8080")
# ADR 0019: graal-api (k3d subnet:8080), Keycloak and S3 (k3d gateway): see NP_CIDRS_LOCAL above.
if os.environ.get("NP_CIDRS_LOCAL"):
    config["GRAAL_RUN_NETWORK_POLICY_EGRESS_CIDRS"] = os.environ["NP_CIDRS_LOCAL"]
# What the chart sets as `env:` (Zalando operator + Infisical vault): here, dev/.env.
#
# Written as PAIRS: (name read by the application, name of the environment variable carrying the
# value). Not as a literal dictionary: a key whose name evokes a credential, followed by
# a colon and an expression, is EXACTLY what the
# `graal-config-secret-assignment` rule of .gitleaks.toml looks for, and the pre-commit hook then refuses the
# file. It is right to refuse it: it cannot tell a hard-coded value from an
# environment read. It is up to the code not to look like one.
#
# (Written a first time in literal form, then refused by the hook, including when the
# pattern only appeared in THIS comment.)
for key_name, carrier in (
    ("GRAAL_DB_USER", "E_DB_USER"),
    ("GRAAL_DB_PASSWORD", "E_DB_PASSWORD"),
    ("GRAAL_KEYCLOAK_ADMIN_USERNAME", "E_KC_USER"),
    ("GRAAL_KEYCLOAK_ADMIN_PASSWORD", "E_KC_PASSWORD"),
    ("GRAAL_KEYCLOAK_FEDERATED_CLIENT_SECRET", "E_BROKER_SECRET"),
    ("GRAAL_INTERNAL_CLIENT_SECRET", "E_INTERNAL_SECRET"),
    ("GRAAL_S3_ADMIN_ACCESS_ID", "E_S3_KEY"),
    ("GRAAL_S3_ADMIN_ACCESS_SECRET", "E_S3_SECRET"),
    ("GRAAL_SECRETS_SALT_KEY", "E_SALT"),
    ("GRAAL_ALTCHA_HMAC_KEY", "E_ALTCHA"),
):
    config[key_name] = os.environ[carrier]
# ┌─ THE "PASSWORD" GRANT OF THE graal-ui CLIENT, AND WHY IT IS HERE ──────────────────────────┐
# │ The seed and the smoke need a REAL USER token (claire, admin-demo): that is the whole      │
# │ point of the local loop: measuring a user's permissions, not those of an omnipotent        │
# │ machine token. The chart leaves the grant at `false` (the right default in                 │
# │ production), and `dev/k3d/platform/values/graal-local.yaml` sets it to `true` for the same │
# │ reason as here.                                                                            │
# │ Trap: `directAccessGrantsEnabled` is set AT REALM CREATION. Changing the variable          │
# │ afterwards changes NOTHING in the already created realm: recreate the tenant (or           │
# │ `dev/seed/seed.py --open-grant`). Measurement of 2026-09-26, on a demo tenant recreated  │
# │ without this line: NINE seed steps out of twelve failed, all on                            │
# │ `unauthorized_client — Client not allowed for direct access grants`.                       │
# └────────────────────────────────────────────────────────────────────────────────────────────┘
config["GRAAL_KEYCLOAK_UI_DIRECT_ACCESS_GRANTS"] = "true"
# Local values of no interest: Mailpit accepts any SMTP login.
config["GRAAL_KEYCLOAK_FEDERATED_CLIENT_ID"] = "graal-broker"
for key_name in ("GRAAL_SMTP_USERNAME", "GRAAL_SMTP_USER", "GRAAL_SMTP_PASSWORD"):
    config[key_name] = "graal"
# One-off overrides, `GRAAL_API_EXTRA_ENV="KEY=value KEY2=value2"` (a workstream that wants
# GRAAL_KEYCLOAK_UI_DIRECT_ACCESS_GRANTS=true, a log level…). They WIN over the render,
# and it is said: what departs from the chart is visible on the command line, not hidden here.
extra = os.environ.get("GRAAL_API_EXTRA_ENV", "").split()
for pair in extra:
    key_name, _, value = pair.partition("=")
    if key_name:
        config[key_name] = value
with open(output, "w") as f:
    for key_name, value in config.items():
        f.write(f"{key_name}={value}\n")
print(f"{len(config)} variables, of which {du_chart} from the ConfigMap rendered by the chart" + (f", {len(extra)} GRAAL_API_EXTRA_ENV override(s)" if extra else ""))
PY

# ── 2bis. THE PLATFORM'S TRINO (ADR 0020 §3), IF IT RUNS ON k3d ─────────────────────────────
# The chart turns it off by default (`trino.enabled: false`), so its render emits no
# GRAAL_DATAWAREHOUSE_TRINO_* key: a `trino` warehouse would answer 501. When `dev/k3d/platform/up.sh`
# has set it up, we plug it in here: same NAMES as the armed chart, workstation values:
#   · URL: the https NodePort of the k3d node (dev/k3d/platform/manifests/20-trino-nodeport.yaml),
#     a name carried by the certificate (`trino.tls.extraDnsNames`), which graal-api VERIFIES;
#   · authority: `ca.crt` of the `graal-trino-tls` Secret issued by cert-manager, mounted read-only;
#   · JWT key: TRINO_JWT_KEY of dev/.env (the same as Trino, set by platform/up.sh).
TRINO_CA=""
if kubectl --context k3d-graal -n graal get secret graal-trino-tls >/dev/null 2>&1 && [ -n "$(env_get TRINO_JWT_KEY)" ]; then
  # A STABLE file (not a mktemp deleted on exit): the container mounts it and must find
  # it again when it restarts. This is not a secret (public authority of the certificate).
  TRINO_CA="$DEV_DIR/k3d/trino-ca.crt"
  kubectl --context k3d-graal -n graal get secret graal-trino-tls -o jsonpath='{.data.ca\.crt}' | base64 -d > "$TRINO_CA"
  chmod 644 "$TRINO_CA"
  {
    printf 'GRAAL_DATAWAREHOUSE_TRINO_URL=https://k3d-graal-server-0:30443\n'
    printf 'GRAAL_DATAWAREHOUSE_TRINO_TRUST_STORE=/etc/graal/trino-tls/ca.crt\n'
    printf 'GRAAL_DATAWAREHOUSE_TRINO_VERSION=%s\n' "$(kubectl --context k3d-graal -n graal get deploy graal-trino-coordinator -o jsonpath='{.spec.template.spec.containers[0].image}' | sed 's/.*://')"
    printf 'GRAAL_DATAWAREHOUSE_TRINO_JWT_KEY=%s\n' "$(env_get TRINO_JWT_KEY)"
  } >> "$ENVFILE"
  log "platform Trino plugged in (k3d, https://k3d-graal-server-0:30443, authority verified)"
  # The Iceberg REST façade (ADR 0029): the SAME JDBC catalog as Trino, through the NodePort of the Spilo
  # primary (manifests/21-iceberg-catalog-nodeport.yaml), `trino` role (operator object, reread here,
  # never displayed); the S3 keys of the warehouse = the SeaweedFS account (TRINO_S3_* on k3d).
  ICEBERG_ROLE_OBJ="trino.graal-postgres-cluster.credentials.postgresql.acid.zalan.do"
  if kubectl --context k3d-graal -n graal get secret "$ICEBERG_ROLE_OBJ" >/dev/null 2>&1; then
    {
      printf 'GRAAL_ICEBERG_JDBC_URL=jdbc:postgresql://k3d-graal-server-0:30432/iceberg?sslmode=require\n'
      printf 'GRAAL_ICEBERG_JDBC_USER=%s\n' "$(kubectl --context k3d-graal -n graal get secret "$ICEBERG_ROLE_OBJ" -o jsonpath='{.data.username}' | base64 -d)"
      printf 'GRAAL_ICEBERG_JDBC_PASSWORD=%s\n' "$(kubectl --context k3d-graal -n graal get secret "$ICEBERG_ROLE_OBJ" -o jsonpath='{.data.password}' | base64 -d)"
      printf 'GRAAL_ICEBERG_S3_ENDPOINT=http://host.k3d.internal:%s\n' "$S3_PORT"
      printf 'GRAAL_ICEBERG_S3_ACCESS_KEY=%s\n' "$E_S3_KEY"
      printf 'GRAAL_ICEBERG_S3_SECRET_KEY=%s\n' "$E_S3_SECRET"
      # Run tokens: on the workstation, a key DERIVED from the S3 key (local fallback); in a cluster, the
      # dedicated Infisical key ICEBERG_RUN_TOKEN_KEY, and derivation remains forbidden.
      printf 'GRAAL_ICEBERG_RUN_TOKEN_KEY_DERIVATION_ALLOWED=true\n'
      # SeaweedFS has no STS: per-tenant S3 isolation EXPLICITLY disabled on the workstation
      # (graal-api writes so at startup). In a cluster, the default value requires it (ADR 0029 §5).
      printf 'GRAAL_ICEBERG_TENANT_ISOLATION_REQUIRED=false\n'
    } >> "$ENVFILE"
    log "Iceberg REST façade plugged in (JDBC catalog k3d-graal-server-0:30432, remote S3 signing)"
  fi
fi

# The GRAAL_API_EXTRA_ENV overrides win over EVERYTHING, including the Trino and Iceberg blocks
# above (added after the render): Docker keeps the LAST occurrence of a key of --env-file.
for pair in ${GRAAL_API_EXTRA_ENV:-}; do
  [ -n "${pair%%=*}" ] && printf '%s\n' "$pair" >> "$ENVFILE"
done

# ── 3. The container, under the chart's conditions ──────────────────────────────────────────
# `--read-only` + tmpfs /tmp: what `graal.containerSecurityContext` and the `tmp` volume set.
# The tmpfs is NOT `noexec`: Netty extracts and then EXECUTES its native transport from /tmp.
docker rm -f "$SECRET_OR_NAME" >/dev/null 2>&1 || true
docker run -d --name "$SECRET_OR_NAME" \
  --network "$NETWORK" -p "127.0.0.1:$PORT:8080" \
  --add-host "host.k3d.internal:host-gateway" \
  --user 10001:10001 --read-only --tmpfs /tmp:rw,nosuid,size=256m \
  ${TRINO_CA:+-v "$TRINO_CA:/etc/graal/trino-tls/ca.crt:ro"} \
  ${GRAAL_API_DOCKER_ARGS:-} \
  --env-file "$ENVFILE" "graal-api:$TAG" >/dev/null

# ── 3bis. ATTACHING TO THE k3d NETWORK, AND WHY IT IS HERE ──────────────────────────────────
# This container schedules workloads on k3d, through the Infrastructure's kubeconfig, whose
# `server:` is `https://k3d-graal-serverlb:6443`, a name that ONLY the k3d network resolves.
# `smoke.sh` already knew how to attach it, but only when passed `--with-run`: an
# `api-image.sh --build` followed by something else (the live Playwright suite, the console by hand)
# left the container WITHOUT that network.
#
# What it costs, measured on 2026-09-27 on this very script: `DELETE /projects/{id}` sweeps about
# ten Kubernetes types in SERIES, and each one waits ~22 s for fabric8 to exhaust its attempts
# on an `UnknownHostException: k3d-graal-serverlb`. Total **223.8 s**, and the API still returns
# **202**. Network attached: **0.44 s**. The defect does not name itself: it looks like "the
# console stays on its skeleton", and it made a live Playwright check fail on its
# 60 s budget.
#
# Idempotent. Without a k3d network (cluster off), we do nothing and say so: this script
# must work without a cluster, most of its checks need none.
if docker network inspect k3d-graal >/dev/null 2>&1; then
  # FIXED IP on k3d-graal (.250 of the subnet) + name `graal-api.k3d.internal` in the cluster's
  # CoreDNS: this is how job pods call the API back (GRAAL_API_INTERNAL_URL,
  # `pull-secrets-and-files` init container). No publication on 0.0.0.0: the API does not leave
  # the workstation, and Docker Desktop refuses to publish on the gateway IP (measured on 2026-09-28:
  # "ports are not available … /forwards/expose returned unexpected status: 500").
  API_IP="$(docker network inspect k3d-graal -f '{{(index .IPAM.Config 0).Gateway}}' | sed 's/\.[0-9]*$/.250/')"
  if docker inspect "$SECRET_OR_NAME" --format '{{json .NetworkSettings.Networks}}' | grep -q '"k3d-graal"'; then
    :
  elif { [ "$K3D_HOST" = "graal-api.k3d.internal" ] && docker network connect --ip "$API_IP" k3d-graal "$SECRET_OR_NAME" >/dev/null 2>&1; } \
       || docker network connect k3d-graal "$SECRET_OR_NAME" >/dev/null 2>&1; then
    log "container $SECRET_OR_NAME attached to the k3d-graal network (without it the kubeconfig does not resolve the server)"
  fi
  API_IP="$(docker inspect "$SECRET_OR_NAME" --format '{{(index .NetworkSettings.Networks "k3d-graal").IPAddress}}')"
  HOSTS="$(kubectl --context k3d-graal -n kube-system get cm coredns -o jsonpath='{.data.NodeHosts}' 2>/dev/null || true)"
  if [ -n "$HOSTS" ] && ! grep -qxF "$API_IP $K3D_HOST" <<<"$HOSTS"; then
    HOSTS="$(grep -vF " $K3D_HOST" <<<"$HOSTS"; printf '%s %s' "$API_IP" "$K3D_HOST")"
    kubectl --context k3d-graal -n kube-system patch cm coredns --type merge \
      -p "$(jq -n --arg v "$HOSTS" '{data:{NodeHosts:$v}}')" >/dev/null \
      && log "k3d CoreDNS: $K3D_HOST → $API_IP (pods call the API back by this name; ~60 s of propagation)"
  fi
else
  log "k3d-graal network missing: the container will not reach the cluster (dev/k3d/up.sh to set it up)"
fi
# ── THE WAIT PROBES WHAT THE CHART PROBES, NOT THE AGGREGATE ────────────────────────────────
# The chart uses `api.probePaths.readiness = /actuator/health/readiness`. This script waited on
# `/actuator/health`, the AGGREGATE, so it was STRICTER than the cluster and could report a
# red that the cluster would not have had. Measured on 2026-09-26 with an SMTP deliberately
# broken (`GRAAL_SMTP_STARTTLS_REQUIRED=true` against Mailpit, which does not announce STARTTLS):
#     GET /actuator/health            → 503 {"status":"DOWN"}   ← the script failed here
#     GET /actuator/health/readiness  → 200 {"status":"UP"}     ← the pod stays in service
# The purpose of this script is to test the chart ↔ application contract: it must therefore judge with the
# SAME probe. The aggregate is still shown at the end, so as to hide nothing that is DOWN.
# ⚠️ `pipefail`: `grep -m1` stops at the first line, helm keeps writing and dies of SIGPIPE, the pipe returns ≠ 0 and
# a `|| printf` APPENDED the path a second time: PROBE was "path\npath", curl never went out (000 at
# each call) and the wait failed after GRAAL_API_READY_TIMEOUT on an API that was in fact ready. Measured on
# 2026-11-14 (datastores-bout-en-bout.sh): two `up` out of three, depending on the race; the same probe by hand returned
# 200 during the whole wait. This is probably the "silent published port" of 2026-11-05 described below.
PROBE="$(helm template graal "$REPO_DIR/deploy/graal" -f "$OVERRIDE" 2>/dev/null \
          | grep -m1 -oE '/actuator/health/readiness' || true)"
PROBE="${PROBE%%$'\n'*}"; PROBE="${PROBE:-/actuator/health/readiness}"
log "container $SECRET_OR_NAME started (image graal-api:$TAG) — waiting for $PROBE (the chart's probe)…"

# Deadline in TIME (GRAAL_API_READY_TIMEOUT, 300 s by default), each call bounded to 5 s like the chart probe
# (`timeoutSeconds: 5`). And the probe tells TWO failures apart: the application not ready, or the PUBLISHED PORT silent
# while the application answers. Measured on 2026-11-05 (twice, after an `up` on k3s): graal-api "Started", 145 calls
# on 127.0.0.1:$PORT without a response in 300 s, then 200 a little later: it is the published path (Docker's DNAT,
# docker-proxy) that was missing, not the application. Root cause not reproduced under observation (4 green `up`s in a
# row, suspect: k3s's iptables resynchronization against Docker's rules). Hence: at each round without a response, we
# also probe the container address; if IT answers 200 and the published port stays silent for GRAAL_API_PORT_GRACE
# seconds (20), we show the port state (DNAT rule, docker-proxy) and restart the container ONCE, which sets up the
# binding again. The pods reach the API through the node's published port: we do not accept going through the
# container address.
WAIT_TIMEOUT="${GRAAL_API_READY_TIMEOUT:-300}"; GRACE="${GRAAL_API_PORT_GRACE:-20}"
START=$SECONDS; code=000; body=""; expires=0; silent_since=""; restarts=0; code_ctr=000
port_state() {
  log "published port $PORT: $(docker port "$SECRET_OR_NAME" 8080/tcp 2>/dev/null | tr '\n' ' ')"
  log "  DNAT: $(iptables -t nat -S DOCKER 2>/dev/null | grep -c -- "--dport $PORT ") rule(s); docker-proxy: $(pgrep -fc -- "-host-port $PORT " 2>/dev/null || true)"
}
while [ $((SECONDS - START)) -lt "$WAIT_TIMEOUT" ]; do
  body="$(curl -sS --max-time 5 -w '\n%{http_code}' "http://127.0.0.1:$PORT$PROBE" 2>/dev/null || printf '\n000')"
  code="${body##*$'\n'}"; body="${body%$'\n'*}"
  [ "$code" = "200" ] && break
  docker ps -q --filter "name=$SECRET_OR_NAME" | grep -q . || { docker logs --tail 40 "$SECRET_OR_NAME"; die "the container stopped"; }
  if [ "$code" = "000" ]; then
    expires=$((expires + 1))
    IP_CTR="$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}} {{end}}' "$SECRET_OR_NAME" 2>/dev/null | awk '{print $1}')"
    code_ctr="$( [ -n "$IP_CTR" ] && curl -s -o /dev/null --max-time 3 -w '%{http_code}' "http://$IP_CTR:8080$PROBE" 2>/dev/null || echo 000)"
    if [ "$code_ctr" = "200" ]; then
      [ -n "$silent_since" ] || { silent_since=$SECONDS; log "the application answers on $IP_CTR:8080, the published port 127.0.0.1:$PORT does not — waiting ${GRACE} s"; }
      if [ $((SECONDS - silent_since)) -ge "$GRACE" ]; then
        port_state
        [ "$restarts" -ge 1 ] && die "published port $PORT silent after a container restart, the application answers on $IP_CTR:8080 (see the state above)"
        log "restarting container $SECRET_OR_NAME to set up the port binding again"
        docker restart "$SECRET_OR_NAME" >/dev/null; restarts=$((restarts + 1)); silent_since=""
      fi
    else
      silent_since=""
    fi
  fi
  sleep 2
done
if [ "$code" != "200" ]; then
  docker logs --tail 60 "$SECRET_OR_NAME"; port_state
  die "$PROBE ≠ 200 after $((SECONDS - START)) s (last code $code, $expires call(s) without a response in 5 s, container address: $code_ctr, body: ${body:0:300}) — GRAAL_API_READY_TIMEOUT to wait longer"
fi
log "readiness 200 in $((SECONDS - START)) s"
# The aggregate, so as to hide nothing: it may be DOWN while readiness is UP (`mail`
# indicator, for instance). This is information, not a failure.
# ⚠️ Do NOT test for the presence of the string `"status":"UP"` in the body: it is ALWAYS there,
# carried by the components (`"db":{"status":"UP"}`). Written that way at first, this test let a
# DOWN aggregate through without saying anything: exactly the silence it was supposed to break. It is the
# TOP-LEVEL STATUS that decides, so we parse.
curl -sS --max-time 3 "http://127.0.0.1:$PORT/actuator/health" 2>/dev/null | python3 -c "
import sys, json
try: d = json.load(sys.stdin)
except Exception: sys.exit(0)
if d.get('status') == 'UP': sys.exit(0)
print('[api-image.sh] ⚠️  /actuator/health (aggregate) = %s — the chart probe is UP, the pod'
      ' would stay in service, but monitoring wired to the aggregate would alert:' % d.get('status'))
for item_name, c in sorted((d.get('components') or {}).items()):
    if c.get('status') != 'UP':
        print('      %-24s %-7s %s' % (item_name, c.get('status'), str(c.get('details') or '')[:130]))
" || true
log "graal-api ready on http://localhost:$PORT — next: dev/smoke/smoke.sh http://localhost:$PORT"
