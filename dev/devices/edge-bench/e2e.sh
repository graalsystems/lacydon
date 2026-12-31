#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# LOCAL end-to-end proof of the event-driven edge (ADR 0085), before the proof on dev (E6).
# The REAL graal-api (repository jar), the REAL broker (config rendered by the chart), the REAL agent (image
# built from devices/agent/Dockerfile.edge-agent) on an isolated k3s whose only way out is squid.
#
#   dev/devices/edge-bench/e2e.sh [all] [--keep]   down → up → test → down; code 0 if all is GREEN
#   dev/devices/edge-bench/e2e.sh up                 brings up the platform and the site (starts from zero)
#   dev/devices/edge-bench/e2e.sh test               checks 0–8 (≈ 20 min) on a running bench
#   dev/devices/edge-bench/e2e.sh down               deletes EVERYTHING this script created, and only that
#
# Variables: E2E_JAR (default backend/app/target/graal-api.jar, COPIED into E2E_WORK at `up`),
#   E2E_WORK (generated state and secrets, 0700, default ~/.cache/graal-edge-e2e/work, deleted by down),
#   E2E_NOT_AFTER (deadline of a run, default PT2M: serves check 5b), E2E_CUT_S (outage, default 60).
#
#   network edge-e2e-plat (10.77.50.0/24)                              network edge-e2e-site (10.77.60.0/24, --internal)
#   ┌─────────────────────────────────────────────────────────────┐    ┌──────────────────────────────────────────────┐
#   │ edge-e2e-postgres · edge-e2e-keycloak · edge-e2e-s3           │    │ k3d edge-e2e-device (k3s, NO port)         │
#   │ edge-e2e-api  (jar, JRE 25, uid 10001, read-only rootfs)      │    │   graal-edge/graal-edge-agent (PSA restr.) │
#   │   alias graal-api-svc.graal.svc : 8080 API, 8082 broker hook  │    │   graal-run/<runs> (Jobs, Deployments)     │
#   │ edge-e2e-rabbitmq alias graal-edge-svc.graal.svc (5672, 15675) │    │                                           │
#   │ edge-e2e-ingress  app.edge-e2e.internal:443 (TLS) ◄────────────┼────┼── CONNECT through edge-e2e-squid:3128     │
#   │   / → graal-api:8080 · =/mqtt → rabbitmq:15675 · /internal 404 │    │                                           │
#   └─────────────────────────────────────────────────────────────┘    └──────────────────────────────────────────────┘
#
# Nothing in common with the `graal`, `graal-rt` clusters, stack A or the E0 bench: its own `edge-e2e-*` names,
# networks and ports. No secret is written outside E2E_WORK; none goes on a command line
# (0600 --env-file files, stdin, or `-e NAME` which reads the docker client's environment).
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../../lib/common.sh
. "$HERE/../../lib/common.sh"
REPO="$(cd "$HERE/../../.." && pwd)"

# ── pins ───────────────────────────────────────────────────────────────────────────────────────────
RABBIT_IMAGE=docker.io/library/rabbitmq:4.3.6@sha256:3e5cc23235b0eb850f604e8ace10d9a9b6d05be3e36730e53522ee9ead707a9e
JRE_IMAGE=eclipse-temurin:25.0.5.1_2-jre@sha256:9d77fb5aea608a432ba5d27f56955e785b8f7f2f646672f702d1c662d4de556c  # = backend/Dockerfile
NGINX_IMAGE=registry.example.com/dockerhub-proxy/library/nginx@sha256:a8b39bd9cf0f83869a2162827a0caf6137ddf759d50a171451b335cecc87d236  # 1.28-alpine
SQUID_IMAGE=docker.io/ubuntu/squid:6.6-24.04_beta
K3S_IMAGE=rancher/k3s:v1.31.14-k3s1
# What k3s v1.31.14 pulls at startup (local-path: the agent's PVC requires it): the site has no way out.
AIRGAP_IMAGES=(docker.io/rancher/mirrored-pause:3.6 docker.io/rancher/mirrored-coredns-coredns:1.13.1
               docker.io/rancher/local-path-provisioner:v0.0.32 docker.io/rancher/mirrored-library-busybox:1.36.1)
# Run image (PUBLIC graal-runtime project, default of graal.runtime.images.python): imported into k3s,
# referenced BY DIGEST (agent policy: require_digest), digest reread in the site's containerd.
RUN_IMAGE_SRC=registry.example.com/graal-runtime/python:3.11
PY_BASE=docker.io/library/python:3.12-slim-bookworm@sha256:54c85f3c47607a77f32adec749d3c81d1348bf25833671f512b26a9b6d778cb3
PY_IMAGE="edge-e0/py:$(sha256sum "$HERE/py.Dockerfile" | cut -c1-12)"   # same image as bench.sh (device.py, platform_net.py)
AGENT_DIR="$REPO/devices/agent"
AGENT_TAG="e2e-$(cd "$AGENT_DIR" && { cat Dockerfile.edge-agent pyproject.toml uv.lock README.md; find graal_edge_agent -name '*.py' | LC_ALL=C sort | xargs cat; } | sha256sum | cut -c1-12)"
AGENT_IMAGE="graal-edge-agent:$AGENT_TAG"

# ── topologie ──────────────────────────────────────────────────────────────────────────────────────
NET_PLATFORM=edge-e2e-plat; SUBNET_PLATFORM=10.77.50.0/24
NET_SITE=edge-e2e-site; SUBNET_SITE=10.77.60.0/24
PG=edge-e2e-postgres; KC=edge-e2e-keycloak; S3=edge-e2e-s3; RABBIT=edge-e2e-rabbitmq; API=edge-e2e-api
INGRESS=edge-e2e-ingress; INGRESS_IP=10.77.50.30; TOOLS=edge-e2e-tools
SQUID=edge-e2e-squid; SQUID_PLATFORM_IP=10.77.50.20; SQUID_SITE_IP=10.77.60.20
HOST=app.edge-e2e.internal                     # the app host the chart renders (domain edge-e2e.internal)
API_ALIAS=graal-api-svc.graal.svc               # the Service names the chart writes into the rendered config
BROKER_ALIAS=graal-edge-svc.graal.svc
HOOK_PORT=8082
CONTAINERS=("$TOOLS" "$INGRESS" "$SQUID" "$API" "$RABBIT" "$S3" "$KC" "$PG")
CLUSTER=edge-e2e-device; NODE="k3d-$CLUSTER-server-0"
TENANT=graal-admin                              # the platform tenant (seed in trial mode)
SITE_NAME="Atelier E2E"; SITE_LOCATION="Lyon — local edge-e2e bench"
E2E_WORK="${E2E_WORK:-${XDG_CACHE_HOME:-$HOME/.cache}/graal-edge-e2e/work}"
E2E_JAR="${E2E_JAR:-$REPO/backend/app/target/graal-api.jar}"
E2E_NOT_AFTER="${E2E_NOT_AFTER:-PT2M}"
E2E_CUT_S="${E2E_CUT_S:-60}"
V="application/vnd.graal.systems.v1"
W="$E2E_WORK"

K()  { docker exec "$NODE" kubectl "$@"; }      # kubectl ON the site (never -i without redirection)
Ki() { docker exec -i "$NODE" kubectl "$@"; }   # manifest on stdin
now_ms() { echo $(( $(date +%s%N) / 1000000 )); }
ok() { printf '| %s | %s | GREEN | %s |\n' "$1" "$2" "$3"; }
ko() { printf '| %s | %s | RED | %s |\n' "$1" "$2" "$3"; FAILURES=$((FAILURES + 1)); }
FAILURES=0
st() { sed -n "s/^$1=//p" "$W/state" 2>/dev/null | tail -1; }          # non-secret state of the bench
st_set() { touch "$W/state"; sed -i "/^$1=/d" "$W/state"; printf '%s=%s\n' "$1" "$2" >> "$W/state"; }
sec() { cat "$W/secrets/$1"; }                                         # a secret, read when needed

# ============================================================================================== down
cmd_down() {
  docker rm -f -v "${CONTAINERS[@]}" >/dev/null 2>&1 || true
  if k3d cluster list -o json 2>/dev/null | jq -e --arg c "$CLUSTER" 'any(.[]; .name == $c)' >/dev/null; then
    k3d cluster delete "$CLUSTER" >/dev/null 2>&1
  fi
  docker network rm "$NET_SITE" "$NET_PLATFORM" >/dev/null 2>&1 || true
  rm -rf "$W"
  log "e2e test bench torn down (${CONTAINERS[*]}, cluster $CLUSTER, networks, $W)"
}

# ================================================================================================ up
pull() { # <image>: docker.io first, otherwise harbor's Docker Hub proxy (same content), then retag
  docker image inspect "$1" >/dev/null 2>&1 && return 0
  docker pull -q "$1" >/dev/null 2>&1 && return 0
  local proxied="registry.example.com/dockerhub-proxy/${1#docker.io/}"
  docker pull -q "$proxied" >/dev/null && docker tag "$proxied" "$1"
}

free_port() { # <start>: first free TCP port (nothing listens, docker has published nothing on it)
  local p
  for p in $(seq "$1" $(( $1 + 200 ))); do
    if [ -z "$(ss -Htln "sport = :$p")" ] && ! docker ps --format '{{.Ports}}' | grep -q ":$p->"; then echo "$p"; return 0; fi
  done
  die "no free port from $1"
}

build_agent() {
  docker image inspect "$AGENT_IMAGE" >/dev/null 2>&1 && return 0
  local base uv
  base="$(sed -n 's/^ARG BASE=//p' "$AGENT_DIR/Dockerfile.edge-agent")"
  uv="$(sed -n 's/^ARG UV_IMAGE=//p' "$AGENT_DIR/Dockerfile.edge-agent")"
  [ -n "$base" ] && [ -n "$uv" ] || die "Dockerfile.edge-agent : ARG BASE / UV_IMAGE introuvables"
  if [ "${E2E_AGENT_BUILD:-commit}" = docker ]; then
    # `docker build` = the workstation's heavy lock (dev/CLAUDE.md), unless the caller already holds it (lock.sh).
    log "agent image $AGENT_IMAGE: docker build of devices/agent/Dockerfile.edge-agent (heavy lock)"
    if [ "${GRAAL_HEAVY_LOCK:-}" = 1 ]; then
      docker build -q -f "$AGENT_DIR/Dockerfile.edge-agent" -t "$AGENT_IMAGE" "$AGENT_DIR" >/dev/null
    else
      timeout --kill-after=60 120m flock -x -o "$("$REPO/dev/lock.sh" path heavy)" \
        docker build -q -f "$AGENT_DIR/Dockerfile.edge-agent" -t "$AGENT_IMAGE" "$AGENT_DIR" >/dev/null
    fi
    return 0
  fi
  # Default: the STEPS of Dockerfile.edge-agent (same pinned BASE and uv, same `uv sync --locked`, same
  # user, same ENV/ENTRYPOINT, shells removed last) in a disposable container + `docker commit`,
  # like the python image of bench.sh: the heavy lock often waits behind a dozen `verify` runs.
  log "agent image $AGENT_IMAGE: steps of Dockerfile.edge-agent replayed (BASE $base)"
  pull "$base"; pull "$uv"
  local b=edge-e2e-agent-build
  docker rm -f "$b" >/dev/null 2>&1 || true
  docker create --name "$b-uv" "$uv" >/dev/null && docker cp "$b-uv:/uv" "$W/uv" >/dev/null && docker rm -f "$b-uv" >/dev/null
  docker run --name "$b" -v "$AGENT_DIR:/ctx:ro" -v "$W/uv:/usr/local/bin/uv:ro" \
    -e UV_COMPILE_BYTECODE=1 -e UV_LINK_MODE=copy -e UV_PYTHON_DOWNLOADS=never -e UV_PROJECT_ENVIRONMENT=/opt/venv \
    --entrypoint /bin/sh "$base" -ec '
      mkdir -p /src && cp /ctx/pyproject.toml /ctx/uv.lock /ctx/README.md /src/ && cp -r /ctx/graal_edge_agent /src/
      find /src -name __pycache__ -prune -exec rm -rf {} +
      cd /src && uv sync -q --locked --no-dev --no-editable
      rm -rf /src /root/.cache
      useradd --uid 10001 --gid 0 --no-create-home --home-dir /nonexistent --shell /usr/sbin/nologin graal-edge
      /usr/bin/rm -f /usr/bin/bash /usr/bin/rbash /usr/bin/dash /usr/bin/sh /bin/sh /bin/bash /bin/dash' >/dev/null
  docker commit --change 'USER 10001' --change 'WORKDIR /tmp' \
    --change 'ENV PATH=/opt/venv/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin' \
    --change 'ENV PYTHONUNBUFFERED=1' --change 'ENV PYTHONDONTWRITEBYTECODE=1' --change 'ENV HOME=/tmp' --change 'ENV TMPDIR=/tmp' \
    --change 'ENTRYPOINT ["/opt/venv/bin/graal-edge-agent"]' --change 'CMD ["run"]' "$b" "$AGENT_IMAGE" >/dev/null
  docker rm -f "$b" >/dev/null
  rm -f "$W/uv"
  docker run --rm --entrypoint /opt/venv/bin/graal-edge-agent "$AGENT_IMAGE" --help >/dev/null || die "unusable agent image"
}

build_py() { # same recipe as bench.sh (no docker build: pip install in a disposable container)
  docker image inspect "$PY_IMAGE" >/dev/null 2>&1 && return 0
  local pins; pins="$(sed -n 's/^RUN pip install --no-cache-dir //p' "$HERE/py.Dockerfile")"
  pull "$PY_BASE"
  docker rm -f edge-e2e-py-build >/dev/null 2>&1 || true
  # shellcheck disable=SC2086  # list of pinned packages
  docker run --name edge-e2e-py-build "$PY_BASE" pip install -q --no-cache-dir --root-user-action=ignore --disable-pip-version-check $pins >/dev/null
  docker commit --change 'USER 65532:65532' --change 'CMD ["python3"]' edge-e2e-py-build "$PY_IMAGE" >/dev/null
  docker rm -f edge-e2e-py-build >/dev/null
}

gen_secrets() {
  local s="$W/secrets" t="$W/tls"
  mkdir -p "$s" "$t" "$W/pki"
  # PKI: disposable CA, Ingress certificate named after the app host (verified by the agent: ca_file).
  openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 2 -subj '/CN=edge-e2e CA' \
    -keyout "$W/pki/ca.key" -out "$t/ca.crt" 2>/dev/null
  openssl req -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -subj "/CN=$HOST" \
    -keyout "$t/tls.key" -out "$W/pki/tls.csr" 2>/dev/null
  printf 'subjectAltName=DNS:%s\nextendedKeyUsage=serverAuth\n' "$HOST" > "$W/pki/ext.cnf"
  openssl x509 -req -in "$W/pki/tls.csr" -CA "$t/ca.crt" -CAkey "$W/pki/ca.key" -CAcreateserial -days 2 \
    -extfile "$W/pki/ext.cnf" -out "$t/tls.crt" 2>/dev/null
  chmod 755 "$t"; chmod 644 "$t/ca.crt" "$t/tls.crt" "$t/tls.key"
  # Command signing key (P-256, PKCS#8): GRAAL_EDGE_SIGNING_KEY. And an ATTACKER key (7b).
  openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$s/edge-signing.pem" 2>/dev/null
  openssl pkey -in "$s/edge-signing.pem" -pubout -out "$W/platform.pub.pem" 2>/dev/null
  openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$s/attacker.pem" 2>/dev/null
  local n
  for n in pg-postgres pg-graal pg-keycloak kc-admin platform-admin seed-client internal-client broker-client \
           s3-key s3-secret amqp salt altcha; do
    openssl rand -hex 24 > "$s/$n"
  done
}

render_chart() {
  # The chart AS IS (edge armed, dedicated hook port), like dev/api-image.sh: the broker config and
  # graal-api's environment come from the render, not from a copy.
  cat > "$W/override.yaml" <<YAML
# DP-1 (2026-11-12): values.yaml no longer carries a registry; that of the bench images.
global: { imageRegistry: registry.example.com }
domain: "edge-e2e.internal"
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
edge:
  enabled: true
  hookPort: $HOOK_PORT
YAML
  helm template graal "$REPO/deploy/graal" -f "$W/override.yaml" --namespace graal > "$W/render.yaml" \
    || die "helm template failed"
  mkdir -p "$W/rabbit/etc" "$W/rabbit/defs"
  python3 - "$W/render.yaml" "$W/rabbit/etc" "$W/api-chart.env" <<'PY'
import sys, yaml, os
rendered_output, etc, envout = sys.argv[1:4]
api = edge = None
for doc in yaml.safe_load_all(open(rendered_output)):
    if doc and doc.get("kind") == "ConfigMap":
        n = doc["metadata"]["name"]
        if n.endswith("-api-config"): api = doc["data"]
        if n.endswith("-edge-config"): edge = doc["data"]
if not api or not edge:
    sys.exit("ConfigMap api-config or edge-config missing from the render")
for k, v in edge.items():
    with open(os.path.join(etc, k), "w") as f: f.write(v)
with open(envout, "w") as f:
    for k, v in api.items(): f.write(f"{k}={v}\n")
PY
  chmod 755 "$W/rabbit" "$W/rabbit/etc"; chmod 644 "$W/rabbit/etc"/*
  chmod 777 "$W/rabbit/defs"   # written by the init (uid 999); E2E_WORK stays 0700 on the host
  grep -q "auth_http.user_path = http://$API_ALIAS:$HOOK_PORT/internal/edge/broker/user" "$W/rabbit/etc/rabbitmq.conf" \
    || die "unexpected render: the broker hook does not target $API_ALIAS:$HOOK_PORT"
}

api_env() { # the environment rendered by the chart + the ENVIRONMENT differences (URLs), like api-image.sh
  local run_image=$1
  {
    cat "$W/api-chart.env"
    printf '%s=%s\n' \
      GRAAL_R2DBC_URL "r2dbc:postgresql://$PG:5432/graal?sslMode=disable" \
      GRAAL_KEYCLOAK_URL "http://localhost:$(st KC_PORT)" \
      GRAAL_KEYCLOAK_ISSUERS "http://localhost:$(st KC_PORT)" \
      GRAAL_KEYCLOAK_AUTH_ENDPOINT_INTERNAL "http://$KC:$(st KC_PORT)" \
      GRAAL_INTERNAL_ACCESS_TOKEN_URI "http://$KC:$(st KC_PORT)/realms/admin/protocol/openid-connect/token" \
      GRAAL_KEYCLOAK_UI_REDIRECT_URIS "http://localhost:5173" \
      GRAAL_KEYCLOAK_UI_DIRECT_ACCESS_GRANTS true \
      GRAAL_KEYCLOAK_FEDERATED_CLIENT_ID graal-broker \
      GRAAL_SMTP_HOST localhost GRAAL_SMTP_PORT 1025 GRAAL_SMTP_USERNAME graal GRAAL_SMTP_USER graal \
      GRAAL_S3_ENDPOINT_INTERNAL "http://$S3:8333" GRAAL_S3_ENDPOINT "http://$S3:8333" \
      GRAAL_API_INTERNAL_URL "http://$API_ALIAS:8080" \
      GRAAL_DB_USER graal GRAAL_KEYCLOAK_ADMIN_USERNAME admin \
      GRAAL_EDGE_RUN_NOT_AFTER "$E2E_NOT_AFTER" \
      GRAAL_RUNTIME_IMAGE_PYTHON "$run_image" \
      JAVA_TOOL_OPTIONS "-XX:MaxRAMPercentage=75"
    # The secrets, as PAIRS (name read by the application, file of E2E_WORK/secrets): no value here.
    local pairs=(GRAAL_DB_PASSWORD pg-graal GRAAL_KEYCLOAK_ADMIN_PASSWORD kc-admin
                  GRAAL_KEYCLOAK_FEDERATED_CLIENT_SECRET broker-client GRAAL_INTERNAL_CLIENT_SECRET internal-client
                  GRAAL_S3_ADMIN_ACCESS_ID s3-key GRAAL_S3_ADMIN_ACCESS_SECRET s3-secret GRAAL_SECRETS_SALT_KEY salt
                  GRAAL_ALTCHA_HMAC_KEY altcha GRAAL_EDGE_BROKER_PASSWORD amqp GRAAL_SMTP_PASSWORD altcha)
    local i
    for ((i = 0; i < ${#pairs[@]}; i += 2)); do printf '%s=%s\n' "${pairs[i]}" "$(sec "${pairs[i + 1]}")"; done
  } > "$W/api.env"
}

wait_http() { # <url> <expected code> <timeout s> [container to watch]
  local i code
  for i in $(seq 1 "$3"); do
    code="$(curl -s -o /dev/null --max-time 3 -w '%{http_code}' "$1" 2>/dev/null || true)"
    [ "$code" = "$2" ] && return 0
    if [ -n "${4:-}" ] && ! docker ps -q --filter "name=^$4\$" | grep -q .; then docker logs --tail 60 "$4" >&2 || true; die "$4 stopped"; fi
    sleep 1
  done
  [ -z "${4:-}" ] || docker logs --tail 60 "$4" >&2 || true
  die "$1 does not answer $2 after $3 s"
}

kcadm() { docker exec "$KC" /opt/keycloak/bin/kcadm.sh "$@" --config /tmp/kcadm.config; }
kcadm_in() { docker exec -i "$KC" /opt/keycloak/bin/kcadm.sh "$@" --config /tmp/kcadm.config; }
kc_client() { kcadm get clients -r "$1" -q "clientId=$2" --fields id,clientId | jq -r --arg c "$2" '.[] | select(.clientId == $c) | .id'; }

bootstrap_keycloak() { # the strict minimum of dev/keycloak/bootstrap.sh, without writing dev/.env
  docker exec "$KC" sh -c '/opt/keycloak/bin/kcadm.sh config credentials --config /tmp/kcadm.config --server "${KC_HOSTNAME}" \
      --realm master --user "${KC_BOOTSTRAP_ADMIN_USERNAME}" --password "${KC_BOOTSTRAP_ADMIN_PASSWORD}"' >/dev/null 2>&1 \
    || die "kcadm: login refused"
  local c id
  for c in graal-seed:seed-client graal-internal:internal-client graal-broker:broker-client; do
    id="$(kc_client admin "${c%%:*}")"; [ -n "$id" ] || die "client ${c%%:*} missing from the admin realm"
    jq -nc --rawfile s "$W/secrets/${c#*:}" '{secret: ($s | rtrimstr("\n"))}' | kcadm_in update "clients/$id" -r admin -f - --merge >/dev/null
  done
  local sa
  for sa in service-account-graal-seed service-account-graal-internal platform-admin; do
    kcadm add-roles -r admin --uusername "$sa" --rolename platform-admin >/dev/null
  done
  id="$(kcadm get users -r admin -q username=platform-admin -q exact=true --fields id | jq -r '.[0].id')"
  jq -nc --rawfile p "$W/secrets/platform-admin" '{type: "password", value: ($p | rtrimstr("\n")), temporary: false}' \
    | kcadm_in update "users/$id/reset-password" -r admin -f - >/dev/null
  # DEV ONLY (same gesture as bootstrap.sh --direct-grants): a USER token without a browser.
  id="$(kc_client admin graal-ui)"
  printf '{"directAccessGrantsEnabled": true}' | kcadm_in update "clients/$id" -r admin -f - --merge >/dev/null
}

squid_conf() {
  mkdir -p "$W/squid"; chmod 755 "$W/squid"
  cat > "$W/squid/squid.conf" <<EOF
# Egress proxy of the SITE (e2e): its only way out. CONNECT to the app host:443 only.
http_port 3128
acl app dstdomain $HOST
acl tls_port port 443
acl CONNECT method CONNECT
http_access allow CONNECT app tls_port
http_access deny all
cache deny all
access_log daemon:/var/log/squid/access.log squid
EOF
  chmod 644 "$W/squid/squid.conf"
}

ingress_conf() { # what the chart's VirtualServer does (_app-vs.tpl): /internal 404, =/mqtt → broker, / → API
  mkdir -p "$W/ingress"; chmod 755 "$W/ingress"
  cat > "$W/ingress/default.conf" <<EOF
server {
  listen 443 ssl;
  server_name $HOST;
  ssl_certificate /etc/nginx/tls/tls.crt;
  ssl_certificate_key /etc/nginx/tls/tls.key;
  client_max_body_size 2m;
  location /internal { return 404 "Not Found"; }
  location /iceberg { return 404 "Not Found"; }
  location = /mqtt {
    proxy_pass http://$BROKER_ALIAS:15675;
    proxy_http_version 1.1;
    proxy_set_header Upgrade \$http_upgrade;
    proxy_set_header Connection "upgrade";
    proxy_set_header Host \$host;
    proxy_buffering off;
    proxy_read_timeout 3600s;
    proxy_send_timeout 3600s;
  }
  location / {
    proxy_pass http://$API_ALIAS:8080;
    proxy_set_header Host \$host;
    proxy_set_header X-Real-IP \$remote_addr;
    proxy_set_header X-Forwarded-For \$proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Proto https;
  }
}
EOF
  chmod 644 "$W/ingress/default.conf"
}

site_cluster() {
  log "site: k3d $CLUSTER on $NET_SITE (internal), preloaded images (agent $AGENT_IMAGE, runs $RUN_IMAGE_SRC)"
  mkdir -p "$W/images"; chmod 755 "$W/images"
  docker save -o "$W/images/site.tar" "${AIRGAP_IMAGES[@]}" "$AGENT_IMAGE" "$RUN_IMAGE_SRC" "$PY_IMAGE"
  chmod 644 "$W/images/site.tar"
  # Internal network = no gateway; k3s refuses to start without a default route (E0 bench): on-link.
  printf '#!/bin/sh\nip route show default | grep -q . || ip route add default dev eth0\n' > "$W/k3d-entrypoint-e2eroute.sh"
  chmod 755 "$W/k3d-entrypoint-e2eroute.sh"
  # local-storage KEPT: the agent's PVC (devices/agent/k8s/pvc.yaml) is on local-path.
  k3d cluster create "$CLUSTER" --image "$K3S_IMAGE" --network "$NET_SITE" --no-lb --servers 1 --agents 0 \
    --volume "$W/images:/var/lib/rancher/k3s/agent/images@server:0" \
    --volume "$W/k3d-entrypoint-e2eroute.sh:/bin/k3d-entrypoint-e2eroute.sh@server:0" \
    --k3s-arg '--disable=traefik,metrics-server,servicelb@server:0' \
    --kubeconfig-update-default=false --kubeconfig-switch-context=false --wait --timeout 240s >/dev/null
  local i
  for i in $(seq 1 60); do K get sa default -n default >/dev/null 2>&1 && break; sleep 2; done
  K wait --for=condition=Ready node --all --timeout=180s >/dev/null
  # The digest of the run image AS the site's containerd knows it: importing a `docker save` archive
  # regenerates the manifest (digest ≠ harbor's) and sets NO `@sha256:` reference (empty repoDigests,
  # measured): a pod that names it by digest would go and pull it, with no way out. We set the reference by digest,
  # which is what a `pull` by digest does on a real site.
  local digest=""
  for i in $(seq 1 60); do
    digest="$(docker exec "$NODE" ctr -n k8s.io images ls 2>/dev/null | awk -v r="$RUN_IMAGE_SRC" '$1 == r {print $3}')"
    [ -n "$digest" ] && break; sleep 2
  done
  [ -n "$digest" ] || die "image $RUN_IMAGE_SRC missing from the site's containerd"
  local ref="${RUN_IMAGE_SRC%:*}@$digest"
  docker exec "$NODE" ctr -n k8s.io images tag "$RUN_IMAGE_SRC" "$ref" >/dev/null
  st_set RUN_IMAGE "$ref"
  log "run image, by digest: $ref"
}

cmd_up() {
  need docker k3d jq openssl helm python3 curl uv ss flock sha256sum
  [ -f "$E2E_JAR" ] || die "jar missing: $E2E_JAR (E2E_JAR=…)"
  cmd_down
  mkdir -p "$W"; chmod 700 "$W"
  umask 077
  : > "$W/state"
  mkdir -p "$W/api"; chmod 755 "$W/api"
  cp "$E2E_JAR" "$W/api/graal-api.jar"; chmod 644 "$W/api/graal-api.jar"
  st_set JAR_SHA256 "$(sha256sum "$W/api/graal-api.jar" | cut -c1-16)"
  st_set JAR_MTIME "$(date -r "$E2E_JAR" '+%F %T')"
  log "jar copied: $E2E_JAR ($(st JAR_MTIME), sha256 $(st JAR_SHA256)…)"

  log "images"
  local img compose_images
  compose_images="$(python3 -c 'import sys,yaml; s=yaml.safe_load(open(sys.argv[1]))["services"]; print(" ".join(s[k]["image"] for k in ("postgres","keycloak","seaweedfs")))' "$REPO/dev/compose.yaml")"
  read -r PG_IMAGE KC_IMAGE S3_IMAGE <<<"$compose_images"
  for img in "${AIRGAP_IMAGES[@]}" "$RABBIT_IMAGE" "$JRE_IMAGE" "$NGINX_IMAGE" "$SQUID_IMAGE" "$K3S_IMAGE" \
             "$RUN_IMAGE_SRC" "$PG_IMAGE" "$KC_IMAGE" "$S3_IMAGE"; do
    pull "$img" || die "image not found: $img"
  done
  build_py
  build_agent

  log "secrets (generated, in $W only)"
  gen_secrets
  st_set API_PORT "$(free_port 18480)"
  st_set MGMT_PORT "$(free_port 18680)"
  st_set KC_PORT "$(free_port 18580)"

  log "networks: $NET_PLATFORM (platform), $NET_SITE (site, internal)"
  docker network create --label edge-e2e --subnet "$SUBNET_PLATFORM" "$NET_PLATFORM" >/dev/null
  docker network create --label edge-e2e --internal --subnet "$SUBNET_SITE" "$NET_SITE" >/dev/null

  site_cluster

  log "PostgreSQL ($PG_IMAGE, init from dev/postgres/init)"
  printf '%s=%s\n' POSTGRES_USER postgres POSTGRES_DB postgres GRAAL_DB_USER graal KEYCLOAK_DB_USER keycloak \
    POSTGRES_PASSWORD "$(sec pg-postgres)" GRAAL_DB_PASSWORD "$(sec pg-graal)" KEYCLOAK_DB_PASSWORD "$(sec pg-keycloak)" > "$W/pg.env"
  docker run -d --name "$PG" --label edge-e2e --network "$NET_PLATFORM" --env-file "$W/pg.env" \
    -v "$REPO/dev/postgres/init:/docker-entrypoint-initdb.d:ro" "$PG_IMAGE" >/dev/null
  local i
  for i in $(seq 1 90); do
    [ "$(docker exec "$PG" sh -c 'PGPASSWORD="${POSTGRES_PASSWORD}" psql -h 127.0.0.1 -U postgres -d postgres -tAc "select count(*) from pg_database where datname in ('"'graal','keycloak'"')"' 2>/dev/null)" = 2 ] && break
    sleep 1
  done

  log "Keycloak ($KC_IMAGE, admin realm imported, port $(st KC_PORT) inside AND outside)"
  printf '%s=%s\n' KC_BOOTSTRAP_ADMIN_USERNAME admin KC_DB postgres KC_DB_URL "jdbc:postgresql://$PG:5432/keycloak" \
    KC_DB_USERNAME keycloak KC_HTTP_PORT "$(st KC_PORT)" KC_HOSTNAME "http://localhost:$(st KC_PORT)" \
    KC_HOSTNAME_BACKCHANNEL_DYNAMIC true KC_HEALTH_ENABLED true KC_LOG_LEVEL warn \
    GRAAL_KC_URL "http://localhost:$(st KC_PORT)" GRAAL_CONSOLE_URL "http://localhost:5173" \
    KC_BOOTSTRAP_ADMIN_PASSWORD "$(sec kc-admin)" KC_DB_PASSWORD "$(sec pg-keycloak)" > "$W/kc.env"
  docker run -d --name "$KC" --label edge-e2e --network "$NET_PLATFORM" -p "127.0.0.1:$(st KC_PORT):$(st KC_PORT)" \
    --env-file "$W/kc.env" -v "$REPO/dev/keycloak/admin-realm.json:/opt/keycloak/data/import/admin-realm.json:ro" \
    -v "$REPO/web/tools/keycloak-theme/graal:/opt/keycloak/themes/graal:ro" "$KC_IMAGE" start-dev --import-realm >/dev/null

  log "SeaweedFS ($S3_IMAGE, entrypoint from dev/seaweedfs)"
  printf '%s=%s\n' S3_ACCESS_KEY "$(sec s3-key)" S3_SECRET_KEY "$(sec s3-secret)" > "$W/s3.env"
  docker run -d --name "$S3" --label edge-e2e --network "$NET_PLATFORM" --env-file "$W/s3.env" \
    -v "$REPO/dev/seaweedfs:/graal:ro" --entrypoint /bin/sh "$S3_IMAGE" /graal/entrypoint.sh \
    server -ip.bind=0.0.0.0 -s3 -s3.port=8333 -s3.config=/tmp/graal-s3.json >/dev/null

  log "RabbitMQ 4.3.6: configuration RENDERED by the chart (edge-configmap.yaml), init container replayed"
  render_chart
  printf '%s=%s\n' EDGE_BROKER_PASSWORD "$(sec amqp)" > "$W/rabbit-init.env"
  docker run --rm --user 999:999 --env-file "$W/rabbit-init.env" -v "$W/rabbit/etc:/etc/rabbitmq:ro" \
    -v "$W/rabbit/defs:/run/graal-edge" "$RABBIT_IMAGE" /bin/sh /etc/rabbitmq/render-definitions.sh >/dev/null
  docker run -d --name "$RABBIT" --label edge-e2e --hostname "$RABBIT" --user 999:999 --network "$NET_PLATFORM" \
    --network-alias "$BROKER_ALIAS" -v "$W/rabbit/etc:/etc/rabbitmq:ro" -v "$W/rabbit/defs:/run/graal-edge:ro" \
    "$RABBIT_IMAGE" >/dev/null

  wait_http "http://localhost:$(st KC_PORT)/realms/admin/.well-known/openid-configuration" 200 180 "$KC"
  log "Keycloak: client secrets, platform-admin password, graal-ui password grant (dev)"
  bootstrap_keycloak

  log "graal-api: the jar ($(st JAR_MTIME)) on JRE 25, uid 10001, read-only rootfs; edge armed, hook on :$HOOK_PORT"
  api_env "$(st RUN_IMAGE)"
  GRAAL_EDGE_SIGNING_KEY="$(sec edge-signing.pem)" \
  docker run -d --name "$API" --label edge-e2e --network "$NET_PLATFORM" --network-alias "$API_ALIAS" \
    -p "127.0.0.1:$(st API_PORT):8080" -p "127.0.0.1:$(st MGMT_PORT):8081" --user 10001:10001 --read-only --tmpfs /tmp:rw,nosuid,size=256m \
    --memory 3g -v "$W/api/graal-api.jar:/app/graal-api.jar:ro" --env-file "$W/api.env" -e GRAAL_EDGE_SIGNING_KEY \
    "$JRE_IMAGE" java -jar /app/graal-api.jar >/dev/null

  log "Ingress ($HOST:443, TLS) and the site's squid"
  ingress_conf; squid_conf
  wait_http "http://127.0.0.1:$(st MGMT_PORT)/actuator/health/readiness" 200 420 "$API"
  # Defect found by this bench (2026-10-19, fixed since: graal.edge.events.dlx dead-letter exchange):
  # graal-api declared graal.edge.events with x-dead-letter-exchange="" (default exchange), which the chart's
  # AMQP permissions do not allow → ACCESS_REFUSED, queue never declared, NO event consumed. Check
  # P says so in RED. E2E_BYPASS_DLX=1 widens the permissions to test the rest on an old jar:
  # this is NOT the chart config.
  local q=""
  for i in $(seq 1 30); do
    q="$(docker exec -u rabbitmq "$RABBIT" rabbitmqctl -q list_queues name --formatter json 2>/dev/null | jq -r '.[].name' | grep -x graal.edge.events || true)"
    [ -n "$q" ] && break; sleep 1
  done
  if [ -z "$q" ]; then
    st_set DLX_REFUSAL "$(docker logs "$API" 2>&1 | grep -m1 -o "ACCESS_REFUSED - [^,]*" || echo 'graal.edge.events queue missing')"
    if [ "${E2E_BYPASS_DLX:-0}" = 1 ]; then
      warn "graal.edge.events not declared ($(st DLX_REFUSAL)): test bench WORKAROUND — write amq.default granted to graal-api, restart"
      docker exec -u rabbitmq "$RABBIT" rabbitmqctl -q set_permissions -p / graal-api '^graal\.edge\.' \
        '^(amq\.topic|amq\.default|graal\.edge\..*)$' '^(amq\.topic|graal\.edge\..*)$' >/dev/null
      docker restart "$API" >/dev/null
      wait_http "http://127.0.0.1:$(st MGMT_PORT)/actuator/health/readiness" 200 420 "$API"
    fi
  fi
  docker run -d --name "$INGRESS" --label edge-e2e --network "$NET_PLATFORM" --ip "$INGRESS_IP" --network-alias "$HOST" \
    -v "$W/ingress/default.conf:/etc/nginx/conf.d/default.conf:ro" -v "$W/tls:/etc/nginx/tls:ro" "$NGINX_IMAGE" >/dev/null
  docker run -d --name "$SQUID" --label edge-e2e --network "$NET_PLATFORM" --ip "$SQUID_PLATFORM_IP" \
    -v "$W/squid/squid.conf:/etc/squid/squid.conf:ro" "$SQUID_IMAGE" >/dev/null
  docker network connect --ip "$SQUID_SITE_IP" "$NET_SITE" "$SQUID"

  log "platform tool ($TOOLS: pika, for the forged command and the internal probes)"
  mkdir -p "$W/tools"; chmod 755 "$W/tools"
  cp "$W/secrets/amqp" "$W/tools/amqp.pw"; cp "$W/secrets/attacker.pem" "$W/tools/attacker.pem"; cp "$W/tls/ca.crt" "$W/tools/ca.crt"
  chmod 644 "$W/tools"/*   # readable by the container (host uid); E2E_WORK stays 0700
  docker run -d --name "$TOOLS" --label edge-e2e --network "$NET_PLATFORM" --user "$(id -u):$(id -g)" --read-only \
    --tmpfs /tmp --cap-drop ALL --security-opt no-new-privileges -v "$HERE:/code:ro" -v "$W/tools:/plat:ro" \
    -e EDGE_TENANT="$TENANT" -e EDGE_AMQP_HOST="$BROKER_ALIAS" -e EDGE_AMQP_PASSWORD_FILE=/plat/amqp.pw \
    -e EDGE_PLATFORM_KEY=/plat/attacker.pem -e EDGE_DEVICE_PUBS=/plat "$PY_IMAGE" sleep infinity >/dev/null

  log "minimal seed (dev/seed, trial mode: tenant $TENANT, platform-admin, previsions project) — --without-env"
  # Without the "storage" step: POST /tenants/{id}/storage returns 500 on this jar (NoSuchMethodError
  # okio.Okio.socket, okhttp 5 and okio 3.6 in BOOT-INF/lib, outside the edge). The test's python jobs
  # therefore go through `module`, without a file library.
  : > "$W/seed.env"; mkdir -p "$W/seed-data"
  GRAAL_DEV_ENV="$W/seed.env" UV_PROJECT_ENVIRONMENT="$W/seed-venv" \
  KEYCLOAK_URL="http://localhost:$(st KC_PORT)" GRAAL_SEED_CLIENT_SECRET="$(sec seed-client)" \
  PLATFORM_ADMIN_PASSWORD="$(sec platform-admin)" KEYCLOAK_ADMIN_USERNAME=admin KEYCLOAK_ADMIN_PASSWORD="$(sec kc-admin)" \
  S3_ACCESS_KEY="$(sec s3-key)" S3_SECRET_KEY="$(sec s3-secret)" GRAAL_SEED_S3_ENDPOINT="http://127.0.0.1:1" \
  GRAAL_SEED_S3_ENDPOINT_INTERNAL="http://$S3:8333" \
    uv run -q --project "$REPO/dev/seed" python "$REPO/dev/seed/seed.py" --api "http://127.0.0.1:$(st API_PORT)" \
      --tenant "$TENANT" --without-env --without-data --data-dir "$W/seed-data" --steps "tenant,project" \
      > "$W/seed.log" 2>&1 || { cat "$W/seed.log" >&2; die "seed failed"; }
  call GET /projects "$V.project+json" >/dev/null
  st_set PROJECT "$(body | jq -r '(if type == "array" then . else (.content // []) end)[] | select(.name == "previsions") | .id' | head -1)"
  [ -n "$(st PROJECT)" ] || die "previsions project missing after the seed"
  log "test bench ready: API http://127.0.0.1:$(st API_PORT), Keycloak http://localhost:$(st KC_PORT), project $(st PROJECT)"
}

# =========================================================================================== REST
TOKEN=""; TOKEN_T=0
token() {
  if [ -z "$TOKEN" ] || [ $(( $(date +%s) - TOKEN_T )) -gt 60 ]; then
    TOKEN="$(curl -sS --max-time 20 -X POST "http://localhost:$(st KC_PORT)/realms/admin/protocol/openid-connect/token" \
      --data-urlencode grant_type=password --data-urlencode client_id=graal-ui --data-urlencode username=platform-admin \
      --data-urlencode "password@-" < <(tr -d '\n' < "$W/secrets/platform-admin") | jq -r '.access_token // empty')"
    TOKEN_T=$(date +%s)
    [ -n "$TOKEN" ] || die "no platform-admin token"
  fi
}
# call <method> <path /api/v1…> <accept> [body] [content-type] → HTTP code; body in $W/body
call() {
  token
  local args=(-sS --max-time 60 -o "$W/body" -w '%{http_code}' -X "$1" -H "Authorization: Bearer $TOKEN"
              -H "X-Tenant: $TENANT" -H "Accept: $3")
  [ -z "${4:-}" ] || args+=(-H "Content-Type: ${5:-$3}" --data-binary "$4")
  curl "${args[@]}" "http://127.0.0.1:$(st API_PORT)/api/v1$2" 2>/dev/null || printf '000'
}
body() { cat "$W/body" 2>/dev/null; }
err()  { jq -r '(.code // "") + " " + ((.message // "") | .[0:160])' "$W/body" 2>/dev/null | head -c 220; }
run_get() { call GET "/jobs/$1/runs/$2" "$V.jobrun+json" >/dev/null; body; }
run_kill() { call PATCH "/jobs/$1/runs/$2" "$V.jobrun+json" '[{"op":"replace","path":"/status","value":"killed"}]' "application/json-patch+json;charset=UTF-8"; }
device_get() { call GET "/devices/$1" "$V.device+json" >/dev/null; body; }
wait_run() { # <job> <run> <jq filter> <timeout s> → the run (JSON) as soon as the filter is true; 1 otherwise
  local i r=""
  for i in $(seq 1 "$4"); do
    r="$(run_get "$1" "$2")"
    if jq -e "$3" <<<"$r" >/dev/null 2>&1; then printf '%s\n' "$r"; return 0; fi
    sleep 1
  done
  printf '%s\n' "$r"; return 1
}
wait_online() { # <device> <true|false> <timeout s>
  local i
  for i in $(seq 1 "$3"); do
    [ "$(device_get "$1" | jq -r '.online')" = "$2" ] && return 0
    sleep 1
  done
  return 1
}
library() { # <file name> <content> → key
  printf '%s' "$2" > "$W/lib-$1"
  token
  curl -sS --max-time 60 -o "$W/body" -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" \
    -H "Accept: $V.blobmetadata+json" -F "filename=@$W/lib-$1;filename=$1;type=application/octet-stream" \
    "http://127.0.0.1:$(st API_PORT)/api/v1/libraries" >/dev/null
  body | jq -r '.[0].key // empty'
}
job_create() { # <body JSON> → id
  call POST "/projects/$(st PROJECT)/jobs" "$V.job+json" "$1" >/dev/null
  body | jq -r '.id // empty'
}
run_create() { # <job> <device> → code; the run in $W/body
  call POST "/jobs/$1/runs" "$V.jobrun+json" "$(jq -nc --arg d "$2" '{name: "edge-e2e", device_id: $d}')"
}
k_runobj() { K -n graal-run get "$1" -l "graal.systems/run-id=${2,,}" -o name 2>/dev/null || true; }   # <type> <run>
site_cut() { docker stop -t 1 "$SQUID" >/dev/null; }
site_restore() { docker start "$SQUID" >/dev/null; }
agent_logs() { K -n graal-edge logs deploy/graal-edge-agent --tail=-1 2>/dev/null || true; }

pod_json() { # site tool pod (device.py of the E0 bench), PSA restricted; <name> <args of device.py…>
  local name=$1; shift
  jq -nc --arg n "$name" --arg img "$PY_IMAGE" --arg t "$TENANT" --arg h "$HOST" --arg ip "$INGRESS_IP" \
    --arg px "$SQUID_SITE_IP:3128" --arg d "$(st DEVICE_B)" --arg o "$(st DEVICE)" '$ARGS.positional as $a | {
    apiVersion: "v1", kind: "Pod", metadata: {name: $n, namespace: "edge-e2e-tools"},
    spec: {restartPolicy: "Never", automountServiceAccountToken: false, enableServiceLinks: false, terminationGracePeriodSeconds: 2,
      securityContext: {runAsNonRoot: true, runAsUser: 65532, runAsGroup: 65532, fsGroup: 65532, seccompProfile: {type: "RuntimeDefault"}},
      containers: [{name: "d", image: $img, imagePullPolicy: "Never", command: (["python3", "-I", "/code/device.py"] + $a),
        env: [{name: "EDGE_TENANT", value: $t}, {name: "EDGE_BROKER_HOST", value: $h}, {name: "EDGE_BROKER_PORT", value: "443"},
              {name: "EDGE_BROKER_IP", value: $ip}, {name: "EDGE_WS_PATH", value: "/mqtt"}, {name: "EDGE_PROXY", value: $px},
              {name: "EDGE_CA", value: "/code/ca.crt"}, {name: "EDGE_KEYS", value: "/keys"},
              {name: "EDGE_PLATFORM_PUB", value: "/code/platform.pub.pem"}, {name: "EDGE_DEVICE", value: $d}, {name: "EDGE_OTHER", value: $o}],
        securityContext: {allowPrivilegeEscalation: false, readOnlyRootFilesystem: true, capabilities: {drop: ["ALL"]}},
        resources: {requests: {cpu: "10m", memory: "32Mi"}, limits: {cpu: "500m", memory: "256Mi"}},
        volumeMounts: [{name: "code", mountPath: "/code", readOnly: true}, {name: "keys", mountPath: "/keys", readOnly: true}]}],
      volumes: [{name: "code", configMap: {name: "edge-code"}}, {name: "keys", ("secret"): {("secretName"): "edge-keys", defaultMode: 288, optional: true}}]}}' --args "$@"
}
site_tool() { # <name> <args of device.py…> → JSON lines of the pod (waits for its end, ≤ 150 s)
  local name=$1; shift
  K -n edge-e2e-tools delete pod "$name" --ignore-not-found --wait=true >/dev/null
  pod_json "$name" "$@" | Ki apply -f - >/dev/null
  local i ph
  for i in $(seq 1 150); do
    ph="$(K -n edge-e2e-tools get pod "$name" -o jsonpath='{.status.phase}' 2>/dev/null || true)"
    case "$ph" in Succeeded|Failed) break ;; esac
    sleep 1
  done
  K -n edge-e2e-tools logs "$name" 2>/dev/null | grep '^{' || true
}

# ============================================================================================ test
apply_file() { # three attempts, like apply_quoted of install.sh: right after its creation, a namespace receives
  # its `default` SA from the controller, and the apply that also sets it loses the race (AlreadyExists, measured here too).
  local trial
  for trial in 1 2 3; do
    Ki apply -f - < "$1" >/dev/null 2>"$W/apply.err" && return 0
    sleep 2
  done
  cat "$W/apply.err" >&2; die "kubectl apply refused: $1"
}

install_agent() { # what install.sh does (GET /api/v1/edge/install.sh), with the manifests of devices/agent/k8s
  K delete namespace graal-edge graal-run --ignore-not-found --wait=true --timeout=180s >/dev/null
  local f
  # The policy as shipped, plus what install.sh writes in it: the registry of the run images (empty = every run refused).
  sed "s|allowed_registries: \[\]|allowed_registries: [${RUN_IMAGE_SRC%/*}]|" "$AGENT_DIR/k8s/policy.yaml" > "$W/policy.yaml"
  grep -q "allowed_registries: \[${RUN_IMAGE_SRC%/*}\]" "$W/policy.yaml" || die "policy.yaml: allowed_registries not found"
  for f in namespaces rbac pvc; do apply_file "$AGENT_DIR/k8s/$f.yaml"; done
  apply_file "$W/policy.yaml"
  # edge-agent.yaml: the lines the served install.sh writes (proxy without credentials, site CA).
  {
    echo "api_url: \"https://$HOST\""
    echo "state_dir: /var/lib/graal-edge"
    echo "policy_file: /etc/graal/policy.yaml"
    echo "run_namespace: graal-run"
    echo "runner_service_account: graal-edge-runner"
    echo "proxy: \"http://$SQUID_SITE_IP:3128\""
    echo "ca_file: /etc/graal/ca.pem"
  } > "$W/edge-agent.yaml"
  jq -n --rawfile c "$W/edge-agent.yaml" --rawfile ca "$W/tls/ca.crt" --arg m "wss://$HOST/mqtt" '{apiVersion: "v1", kind: "ConfigMap",
      metadata: {name: "graal-edge-agent-config", namespace: "graal-edge", labels: {"app.kubernetes.io/part-of": "graal"}},
      data: {"edge-agent.yaml": $c, "mqtt-url": ($m + "\n"), "ca.pem": $ca}}' | Ki apply -f - >/dev/null
  # The code: a Secret from a file (stdin), never on a command line.
  Ki -n graal-edge create secret generic graal-edge-enroll --from-file=code=/dev/stdin < "$W/secrets/code" >/dev/null
  local sha; sha="$(cat "$W/edge-agent.yaml" "$W/tls/ca.crt" | sha256sum | cut -c1-64)"
  sed -e "s|image: registry.example.com/graal-runtime/edge-agent|image: $AGENT_IMAGE|" \
      -e "s|graal.systems/config-sha256: \"manual\"|graal.systems/config-sha256: \"$sha\"|" "$AGENT_DIR/k8s/deployment.yaml" \
    | Ki apply -f - >/dev/null
}

cmd_test() {
  [ -s "$W/state" ] || die "test bench missing: $0 up"
  umask 077
  # A check that fails on the way must become a RED line, not a silent stop of the script.
  set +e
  echo
  echo "| # | Check | Result | Proof |"
  echo "|---|---|---|---|"
  local out x y r t0 code dt i

  # ---- P. the broker as the chart renders it: can graal-api declare and consume graal.edge.events?
  local qt; qt="$(docker exec -u rabbitmq "$RABBIT" rabbitmqctl -q list_queues name type consumers --formatter json 2>/dev/null \
    | jq -c '[.[] | select(.name == "graal.edge.events")] | first // empty')"
  if [ -z "$(st DLX_REFUSAL)" ] && [ -n "$qt" ]; then
    ok P "graal.edge.events queue declared by graal-api with the AMQP permissions rendered by the chart" "$qt"
  else
    ko P "graal.edge.events queue declared by graal-api with the AMQP permissions rendered by the chart" \
      "at startup: \"$(st DLX_REFUSAL)\" — queue never declared, no event consumed (chart permissions: configure ^graal\\.edge\\. ; write/read ^(amq\\.topic|graal\\.edge\\..*)\$). Queue after a possible workaround (E2E_BYPASS_DLX=1): $qt"
  fi

  # ---- 0. the site: no way out except CONNECT <app>:443 through squid
  K create namespace edge-e2e-tools --dry-run=client -o yaml | Ki apply -f - >/dev/null
  K label namespace edge-e2e-tools pod-security.kubernetes.io/enforce=restricted --overwrite >/dev/null
  jq -n --rawfile dev "$HERE/device.py" --rawfile lib "$HERE/edgelib.py" --rawfile ca "$W/tls/ca.crt" --rawfile pp "$W/platform.pub.pem" \
    '{apiVersion: "v1", kind: "ConfigMap", metadata: {name: "edge-code", namespace: "edge-e2e-tools"},
      data: {"device.py": $dev, "edgelib.py": $lib, "ca.crt": $ca, "platform.pub.pem": $pp}}' | Ki apply -f - >/dev/null
  out="$(site_tool e2e-probe probe | tail -1)"
  if [ -z "$(docker port "$NODE" 2>/dev/null)" ] && jq -e '(.direct | startswith("closed")) and .connect_broker_443 == "200" and .connect_broker_5672 == "403" and .connect_internet == "403"' <<<"$out" >/dev/null 2>&1; then
    ok 0 "Isolated site: no published port, Ingress unreachable directly, squid only allows CONNECT $HOST:443" \
      "$(jq -r '"direct \(.direct) ; CONNECT app:443 → \(.connect_broker_443), app:5672 → \(.connect_broker_5672), 1.1.1.1:443 → \(.connect_internet)"' <<<"$out")"
  else ko 0 "Isolated site" "$out"; fi

  # ---- 1. enrollment: POST /enrollments → code + command; the agent enrolls on its own through squid
  code="$(call POST /enrollments "$V.enrollment+json" "$(jq -nc --arg n "$SITE_NAME" --arg l "$SITE_LOCATION" \
           '{description: "edge-e2e", metadata: {name: $n, location: $l, country: "FR"}}')")"
  local code_ok cmd; code_ok="$(body | jq -r '.code // empty')"; cmd="$(body | jq -r '.install_command // empty')"
  printf '%s' "$code_ok" > "$W/secrets/code"
  st_set ENROLLMENT "$(body | jq -r '.id // empty')"
  t0="$(now_ms)"
  install_agent
  local dev=""
  for i in $(seq 1 240); do
    call GET /devices "$V.device+json" >/dev/null
    dev="$(body | jq -c --arg n "$SITE_NAME" '[(if type == "array" then . else (.content // []) end)[] | select(.name == $n and .online == true)] | last // empty')"
    [ -n "$dev" ] && break; sleep 1
  done
  dt=$(( ($(now_ms) - t0) / 1000 ))
  st_set DEVICE "$(jq -r '.id // empty' <<<"${dev:-null}" 2>/dev/null)"
  local pod; pod="$(K -n graal-edge get pod -l app.kubernetes.io/name=graal-edge-agent -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)"
  local tunnels; tunnels="$(docker exec "$SQUID" cat /var/log/squid/access.log 2>/dev/null | grep -c "CONNECT $HOST:443" || true)"
  if [[ "$code" =~ ^20[01]$ ]] && [[ "$code_ok" =~ ^[A-HJ-NP-Z2-9]{4}-[A-HJ-NP-Z2-9]{4}$ ]] \
     && [ "$cmd" = "curl -fsSL https://$HOST/api/v1/edge/install.sh | sudo sh -s -- --code $code_ok" ] \
     && jq -e --arg l "$SITE_LOCATION" --arg p "$pod" '.online == true and .mode == "agent" and .location == $l and .properties.hostname == $p and .type == "edge-agent"' <<<"$dev" >/dev/null 2>&1; then
    ok 1 "Enrollment: code + installation command; the agent (real pod, PSA restricted) enrolls on its own through squid, device online" \
      "POST /enrollments → $code, code XXXX-XXXX, install_command = \`curl -fsSL https://$HOST/api/v1/edge/install.sh | sudo sh -s -- --code …\`; device $(st DEVICE | cut -c1-8) online:true in $dt s, mode $(jq -r .mode <<<"$dev"), name '$(jq -r .name <<<"$dev")', location '$(jq -r .location <<<"$dev")' (hostname $pod kept in properties.hostname), agent $(jq -r .agent_version <<<"$dev"); squid: $tunnels CONNECT tunnel(s) $HOST:443"
  else
    ko 1 "Enrollment and going online" "POST /enrollments → $code; code=${code_ok:+present} cmd=[$cmd]; device=[$(jq -c '{name,location,mode,online,type,properties}' <<<"${dev:-null}" 2>/dev/null)] pod=$pod after $dt s; agent: $(agent_logs | tail -3 | tr '\n' ' ' | cut -c1-400)"
    echo; warn "no device online: the following checks are meaningless"; return 0
  fi
  local D; D="$(st DEVICE)"
  K -n graal-edge delete secret graal-edge-enroll --ignore-not-found >/dev/null   # like install.sh once online

  # ---- 2. GET /edge/keys: envelope signed by the platform key, applied by the agent
  curl -sS --max-time 20 -o "$W/keys.json" "http://127.0.0.1:$(st API_PORT)/api/v1/edge/keys"
  jq -r '.payload' "$W/keys.json" | base64 -d > "$W/keys.payload"; jq -r '.sig' "$W/keys.json" | base64 -d > "$W/keys.sig"
  local kid; kid="$(openssl pkey -pubin -in "$W/platform.pub.pem" -outform DER 2>/dev/null | sha256sum | cut -c1-16)"
  local verif; verif="$(openssl dgst -sha256 -verify "$W/platform.pub.pem" -signature "$W/keys.sig" "$W/keys.payload" 2>&1 || true)"
  out="$(K -n graal-edge exec deploy/graal-edge-agent -- /opt/venv/bin/python -c 'import json;print(json.dumps(json.load(open("/var/lib/graal-edge/platform-keys.json"))))' 2>/dev/null || true)"
  local refused; refused="$(agent_logs | grep -c 'list of platform keys refused' || true)"
  if [ "$verif" = "Verified OK" ] && [ "$(jq -r .kid "$W/keys.json")" = "$kid" ] && jq -e '.kind == "keys"' "$W/keys.payload" >/dev/null \
     && jq -e --arg k "$kid" --arg d "$D" '.format == 2 and .device_id == $d and .anchor_kid == $k and (.keys | map(.kid) | index($k) != null) and .at > 0' <<<"$out" >/dev/null 2>&1 \
     && [ "$refused" = 0 ]; then
    ok 2 "GET /edge/keys: §3 envelope signed by the platform key, verified and applied by the agent" \
      "openssl: $verif (kid $kid = SHA-256 SPKI); payload kind=keys, $(jq '.body.keys | length' "$W/keys.payload") key(s); agent: platform-keys.json format 2, anchor $kid, at=$(jq -r .at <<<"$out"), 0 refusals in the log"
  else ko 2 "GET /edge/keys accepted by the agent" "openssl=[$verif] kid=$(jq -r .kid "$W/keys.json") expected $kid; agent=[$out] refusals=$refused"; fi

  # ---- 3. a python job (file library) started with device_id → delivered, complete, logs, results
  # `python` jobs in `module` mode (python3 -m timeit -n 1 -r 1 <statement>): the code fits in the
  # parameters, without a file library (see the seed: tenant storage unavailable on this jar).
  local J_OK J_LONG R
  J_OK="$(job_create '{"name":"edge-e2e-python","description":"dev/devices/edge-bench/e2e.sh","timeout_seconds":600,"max_retries":0,
          "parameters":["-n","1","-r","1","import os, platform; print(\"graal-edge-e2e python\", platform.python_version(), \"uid\", os.getuid(), \"device\", os.environ.get(\"GRAAL_DEVICE\")); print(\"GRAAL_RUN_RESULTS {\\\"ok\\\": 1}\")"],
          "options":{"type":"python","module":"timeit","instance_type":"Standard_Development_D0_v1"}}')"
  J_LONG="$(job_create '{"name":"edge-e2e-long","description":"dev/devices/edge-bench/e2e.sh","timeout_seconds":1800,"max_retries":0,
          "parameters":["-n","1","-r","1","import time; print(\"graal-edge-e2e long\", flush=True); time.sleep(900)"],
          "options":{"type":"python","module":"timeit","instance_type":"Standard_Development_D0_v1"}}')"
  st_set J_OK "$J_OK"; st_set J_LONG "$J_LONG"
  t0="$(now_ms)"
  code="$(run_create "$J_OK" "$D")"; R="$(body | jq -r '.id // empty')"
  local first; first="$(body | jq -c '{status, delivery}' 2>/dev/null)"
  r="$(wait_run "$J_OK" "$R" '.status == "complete" or .status == "failed"' 240 || true)"
  dt=$(( ($(now_ms) - t0) / 1000 ))
  call GET "/jobs/$J_OK/runs/$R/logs" "$V.log+json" >/dev/null; cp "$W/body" "$W/logs-ok.json"
  local line; line="$(jq -r '[.[]?.message // empty] | map(select(test("graal-edge-e2e python"))) | first // empty' "$W/logs-ok.json" 2>/dev/null)"
  local results; results="$(jq -c '.metadata.results // empty' <<<"$r" 2>/dev/null)"
  if [ -z "$results" ]; then
    call GET "/jobs/$J_OK/runs/$R/events" "$V.event+json" >/dev/null
    results="$(body | jq -c '[(if type == "array" then . else (.content // []) end)[]? | .metadata.results // empty] | first // empty' 2>/dev/null)"
  fi
  if [[ "$code" =~ ^20[01]$ ]] && jq -e '.status == "complete" and .delivery.state == "accepted"' <<<"$r" >/dev/null 2>&1 \
     && [ -n "$line" ] && [ "$(jq -c . <<<"${results:-null}" 2>/dev/null)" = '{"ok":1}' ]; then
    ok 3 "Python run on the device: delivered (accepted), complete, logs reread, GRAAL_RUN_RESULTS results sent back" \
      "POST /jobs/{id}/runs (device_id) → $code $first; complete in $dt s, delivery $(jq -c '.delivery | {state}' <<<"$r"); log: '${line:0:90}'; results $results"
  else ko 3 "Python run on the device" "POST → $code $(err); run=$(jq -c '{status, delivery, metadata}' <<<"$r" 2>/dev/null | cut -c1-300); log=[${line:0:80}] results=[$results]; agent: $(agent_logs | grep -i -E 'refusal|error|rejet' | tail -2 | cut -c1-300)"; fi

  # ---- 4. cancellation of a long run → killed, Job deleted on the device
  code="$(run_create "$J_LONG" "$D")"; R="$(body | jq -r '.id // empty')"
  r="$(wait_run "$J_LONG" "$R" '.status == "running"' 180 || true)"
  local had; had="$(k_runobj jobs "$R")"
  t0="$(now_ms)"
  code="$(run_kill "$J_LONG" "$R")"
  r="$(wait_run "$J_LONG" "$R" '.status == "killed"' 60 || true)"
  local gone="" left=""
  for i in $(seq 1 90); do left="$(k_runobj jobs "$R")"; [ -z "$left" ] && { gone=1; break; }; sleep 1; done
  dt=$(( ($(now_ms) - t0) / 1000 ))
  if [ -n "$had" ] && [[ "$code" =~ ^20[0-9]$ ]] && [ "$(jq -r .status <<<"$r")" = killed ] && [ -n "$gone" ]; then
    ok 4 "Cancellation of a long run: killed, Job removed from the device" "Job $had present during the run; PATCH status=killed → $code; run killed, Job absent from graal-run $dt s later"
  else ko 4 "Cancellation" "Job while_running=[$had] PATCH → $code $(err) ; run=$(jq -c '{status,delivery}' <<<"$r") ; Job remaining=[$left]"; fi

  # ---- 5. site outage: run queued during the outage, delivered on return; expired run → RUN_EXPIRED
  site_cut; t0="$(now_ms)"
  local off=""; wait_online "$D" false 90 && off="$(( ($(now_ms) - t0) / 1000 )) s"
  code="$(run_create "$J_OK" "$D")"; R="$(body | jq -r '.id // empty')"
  sleep 20
  local during; during="$(run_get "$J_OK" "$R" | jq -c '{status, delivery: .delivery.state}')"
  local before_restore; before_restore="$(k_runobj jobs "$R")"
  sleep $(( E2E_CUT_S > 20 ? E2E_CUT_S - 20 : 0 ))
  site_restore; local t_back; t_back="$(now_ms)"
  r="$(wait_run "$J_OK" "$R" '.status == "complete" or .status == "failed"' 240 || true)"
  local back_s=$(( ($(now_ms) - t_back) / 1000 ))
  local on=""; wait_online "$D" true 120 && on=1
  if [ -n "$off" ] && jq -e '.status != "complete" and .status != "running" and .delivery != "accepted"' <<<"$during" >/dev/null && [ -z "$before_restore" ] \
     && jq -e '.status == "complete" and .delivery.state == "accepted"' <<<"$r" >/dev/null 2>&1 && [ -n "$on" ]; then
    ok 5a "Outage of $E2E_CUT_S s (squid stopped): run started during the outage kept queued, delivered and complete on return" \
      "online:false $off after squid stopped (Will); during the outage $during, no Job on the site; link back → complete in $back_s s, delivery accepted; online:true seen again"
  else ko 5a "Run queued during the outage" "offline=[$off] during=$during Job=[$before_restore] after=$(jq -c '{status,delivery}' <<<"$r") online=[$on]"; fi

  site_cut; t0="$(now_ms)"
  wait_online "$D" false 90 || true
  code="$(run_create "$J_OK" "$D")"; R="$(body | jq -r '.id // empty')"
  log "5b: outage held beyond not_after ($E2E_NOT_AFTER) + platform margin"
  r="$(wait_run "$J_OK" "$R" '.status == "failed"' 420 || true)"
  dt=$(( ($(now_ms) - t0) / 1000 ))
  call GET "/jobs/$J_OK/runs/$R/events" "$V.event+json" >/dev/null; cp "$W/body" "$W/events-expired.json"
  local reason; reason="$(jq -r '[(if type == "array" then . else (.content // []) end)[]? | .metadata.reason // empty] | map(select(. == "RUN_EXPIRED")) | first // empty' "$W/events-expired.json" 2>/dev/null)"
  [ -n "$reason" ] || reason="$(jq -r '.delivery.reason // empty' <<<"$r" | grep -o RUN_EXPIRED || true)"
  site_restore
  wait_online "$D" true 120 || true
  sleep 15
  local ghost; ghost="$(k_runobj jobs "$R")"
  if [ "$(jq -r .status <<<"$r")" = failed ] && [ "$reason" = RUN_EXPIRED ] && [ -z "$ghost" ]; then
    ok 5b "Run expired during the outage (not_after $E2E_NOT_AFTER): failed RUN_EXPIRED, never started when the link returned" \
      "failed $dt s after squid stopped, reason $reason, delivery $(jq -c '.delivery | {state, reason}' <<<"$r"); 15 s after the return: no Job of this run on the site"
  else ko 5b "RUN_EXPIRED" "run=$(jq -c '{status, delivery}' <<<"$r") reason=[$reason] after $dt s; Job on return=[$ghost]; events: $(jq -c '[(if type == "array" then . else (.content // []) end)[]? | {type, message: (.message // "" | .[0:60]), reason: .metadata.reason}]' "$W/events-expired.json" 2>/dev/null | cut -c1-300)"; fi

  # ---- 6. continuous service (docker): runs, survives an outage, removed by the desired state
  local run_image; run_image="$(st RUN_IMAGE)"
  local J_SVC; J_SVC="$(job_create "$(jq -nc --arg i "$run_image" '{name: "edge-e2e-service", description: "dev/devices/edge-bench/e2e.sh", continuous: true, max_retries: 0,
      options: {type: "docker", image: $i, instance_type: "Standard_Development_D0_v1", command: "while true; do echo graal-edge-e2e-tick $(date +%s); sleep 5; done"}}')")"
  code="$(run_create "$J_SVC" "$D")"; local RS; RS="$(body | jq -r '.id // empty')"
  local dep="" ready=""
  for i in $(seq 1 180); do
    dep="$(k_runobj deployments "$RS")"
    [ -n "$dep" ] && ready="$(K -n graal-run get "$dep" -o jsonpath='{.status.readyReplicas}' 2>/dev/null)"
    [ "${ready:-0}" = 1 ] && break; sleep 1
  done
  local pod_uid; pod_uid="$(K -n graal-run get pods -l "graal.systems/run-id=${RS,,}" -o jsonpath='{.items[0].metadata.uid}' 2>/dev/null)"
  site_cut
  sleep "$E2E_CUT_S"
  local uid_after restarts ticks
  uid_after="$(K -n graal-run get pods -l "graal.systems/run-id=${RS,,}" -o jsonpath='{.items[0].metadata.uid}' 2>/dev/null)"
  restarts="$(K -n graal-run get pods -l "graal.systems/run-id=${RS,,}" -o jsonpath='{.items[0].status.containerStatuses[0].restartCount}' 2>/dev/null)"
  ticks="$(K -n graal-run logs "${dep/deployment.apps\//deploy/}" --since="$((E2E_CUT_S - 5))s" 2>/dev/null | grep -c graal-edge-e2e-tick || true)"
  site_restore; wait_online "$D" true 120 || true
  if [ "${ready:-0}" = 1 ] && [ -n "$pod_uid" ] && [ "$uid_after" = "$pod_uid" ] && [ "${restarts:-x}" = 0 ] && [ "${ticks:-0}" -ge 5 ]; then
    ok 6a "Continuous docker service on the device: Deployment ready, runs DURING an outage of $E2E_CUT_S s" \
      "POST run (continuous) → $code; $dep ready; same pod (uid ${pod_uid:0:8}), 0 restarts, $ticks 'tick' lines written during the outage"
  else ko 6a "Service continu" "POST → $code $(err) ; dep=[$dep] ready=[$ready] uid=${pod_uid:0:8}→${uid_after:0:8} restarts=[$restarts] ticks=[$ticks]; agent: $(agent_logs | grep -i -E 'refusal|desired|error' | tail -2 | cut -c1-300)"; fi
  t0="$(now_ms)"; code="$(run_kill "$J_SVC" "$RS")"
  gone=""
  local end_at=$(( $(date +%s) + 150 ))
  while [ "$(date +%s)" -lt "$end_at" ]; do [ -z "$(k_runobj deployments "$RS")" ] && { gone=1; break; }; sleep 2; done
  dt=$(( ($(now_ms) - t0) / 1000 ))
  r="$(run_get "$J_SVC" "$RS")"
  if [[ "$code" =~ ^20[0-9]$ ]] && [ -n "$gone" ]; then
    ok 6b "Service stop: removed from the device by the desired state (generation + 1)" "PATCH status=killed → $code, run $(jq -r .status <<<"$r"); Deployment absent from graal-run $dt s later"
  else ko 6b "Service stop" "PATCH → $code $(err); run $(jq -r .status <<<"$r"); Deployment still there after $dt s"; fi
  # 6c: does DELETING the job of a running service (DELETE /jobs/{id}) remove it too?
  code="$(run_create "$J_SVC" "$D")"; RS="$(body | jq -r '.id // empty')"
  end_at=$(( $(date +%s) + 180 ))
  while [ "$(date +%s)" -lt "$end_at" ]; do [ -n "$(k_runobj deployments "$RS")" ] && break; sleep 2; done
  local present; present="$(k_runobj deployments "$RS")"
  t0="$(now_ms)"; code="$(call DELETE "/jobs/$J_SVC" "$V.job+json")"
  gone=""
  local end_at=$(( $(date +%s) + 150 ))
  while [ "$(date +%s)" -lt "$end_at" ]; do [ -z "$(k_runobj deployments "$RS")" ] && { gone=1; break; }; sleep 2; done
  dt=$(( ($(now_ms) - t0) / 1000 ))
  if [ -n "$present" ] && [[ "$code" =~ ^20[0-9]$ ]] && [ -n "$gone" ]; then
    ok 6c "Deletion of the job of a running service: removed from the device" "DELETE /jobs/{id} → $code; Deployment absent $dt s later"
  else
    ko 6c "Deletion of the job of a running service" "Deployment before=[$present]; DELETE /jobs/{id} → $code; Deployment STILL on the site $dt s later: $(k_runobj deployments "$RS")"
  fi

  # ---- 7. security
  # 7a: a SECOND device (real enrollment: code + CSR) cannot read the first one's topic.
  call POST /enrollments "$V.enrollment+json" '{"description":"edge-e2e B","metadata":{"name":"Site B E2E"}}' >/dev/null
  body | jq -r '.code' > "$W/secrets/code-b"
  mkdir -p "$W/devb"; openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$W/devb/key.pem" 2>/dev/null
  openssl req -new -key "$W/devb/key.pem" -subj "/CN=site-b" -sha256 -out "$W/devb/csr.pem" 2>/dev/null
  code="$(jq -nc --rawfile c "$W/secrets/code-b" --rawfile r "$W/devb/csr.pem" '{code: ($c | rtrimstr("\n")), csr: $r, name: "site-b", agent_version: "e2e"}' \
    | curl -sS --max-time 30 -o "$W/devb/enroll.json" -w '%{http_code}' -X POST -H 'Content-Type: application/json' --data-binary @- \
        "http://127.0.0.1:$(st API_PORT)/api/v1/edge/enroll")"
  st_set DEVICE_B "$(jq -r '.device_id // empty' "$W/devb/enroll.json")"
  local B; B="$(st DEVICE_B)"
  jq -n --rawfile k "$W/devb/key.pem" --arg n "$B.pem" '{apiVersion: "v1", kind: "Secret", metadata: {name: "edge-keys", namespace: "edge-e2e-tools"}, stringData: {($n): $k}}' \
    | Ki apply -f - >/dev/null
  local v_ok v_cid acl
  v_ok="$(site_tool e2e-valid connect valid | tail -1)"
  v_cid="$(site_tool e2e-clientid connect clientid | tail -1)"
  acl="$(site_tool e2e-acl acl)"
  x="$(jq -rs --arg op "subscribe cmd of the other" 'map(select(.op == $op)) | first | .outcome // "absent"' <<<"$acl" 2>/dev/null)"
  y="$(jq -rs 'map(select(.op == "subscribe own cmd")) | first | .outcome // "absent"' <<<"$acl" 2>/dev/null)"
  if [ "$code" = 201 ] && [ "$(jq -r .connected <<<"$v_ok")" = true ] && [ "$(jq -r .connected <<<"$v_cid")" = false ] \
     && [ "$y" = granted ] && [[ "$x" == refused* ]]; then
    ok 7a "A second device (enrolled by code + CSR) does not read the first one's topic" \
      "B ${B:0:8}: POST /edge/enroll → 201; valid connection → accepted; client_id graal-<A> with B's token → refused ($(jq -r .reason <<<"$v_cid" | cut -c1-40)); subscribe own cmd → $y; subscribe cmd of A → $x"
  else ko 7a "Isolation between devices" "enroll → $code; valid=[$v_ok] clientid=[$v_cid]; own=$y other=$x; acl=$(jq -rsc 'map("\(.op)=\(.outcome)")' <<<"$acl" 2>/dev/null | cut -c1-300)"; fi

  # 7b: a FORGED command (signed by another key), published on amq.topic with the broker account.
  local before_jobs; before_jobs="$(K -n graal-run get jobs -o name 2>/dev/null | wc -l)"
  out="$(docker exec "$TOOLS" python3 -I /code/plat.py publish "$D" 1 2>&1 | tail -1)"
  local fid; fid="$(jq -r '.ids[0] // empty' <<<"$out" 2>/dev/null)"
  local seen=""
  for i in $(seq 1 30); do
    # The id is searched by its FIRST segment: the agent's masking of enrollment codes (log.py,
    # [A-Z2-9]{4}-[A-Z2-9]{4}) swallows UUID segments made of digits 2-9 (measured: "47c9ad43-[code masked]-…").
    seen="$(agent_logs | grep -F "\"message_id\": \"${fid:0:8}-" | grep -E 'not authentic|refused' | tail -1)"
    [ -n "$seen" ] && break; sleep 1
  done
  local after_jobs; after_jobs="$(K -n graal-run get jobs -o name 2>/dev/null | wc -l)"
  if [ -n "$fid" ] && [ -n "$seen" ] && [ "$after_jobs" -le "$before_jobs" ]; then
    ok 7b "Forged command (another key) published on amq.topic with the broker's AMQP account: rejected by the agent" \
      "command ${fid:0:8} → agent: '$(jq -r '.msg // .message // empty' <<<"$seen" 2>/dev/null | cut -c1-60)' ($(jq -r '.reason // empty' <<<"$seen" 2>/dev/null)); no Job created"
  else ko 7b "Forged command" "publication=[$out]; agent log=[$seen]; Jobs $before_jobs → $after_jobs"; fi

  # 7c: the broker hook only exists on its dedicated port.
  local pub_code hook ing
  pub_code="$(curl -s -o /dev/null -w '%{http_code}' -X POST --data 'username=x&password=y' "http://127.0.0.1:$(st API_PORT)/internal/edge/broker/user")"
  hook="$(docker exec "$TOOLS" python3 -I -c 'import sys,urllib.request as u
r=u.urlopen(u.Request(sys.argv[1], data=b"username=x&password=y", method="POST"), timeout=10); print(r.status, r.read().decode())' \
          "http://$API_ALIAS:$HOOK_PORT/internal/edge/broker/user" 2>&1 | tail -1)"
  ing="$(docker exec "$TOOLS" python3 -I -c 'import sys,ssl,urllib.request as u,urllib.error as e
ctx=ssl.create_default_context(cafile="/plat/ca.crt")
try:
    r=u.urlopen(u.Request(sys.argv[1], data=b"username=x&password=y", method="POST"), timeout=10, context=ctx); print(r.status)
except e.HTTPError as x: print(x.code)' "https://$HOST/internal/edge/broker/user" 2>&1 | tail -1)"
  if [ "$pub_code" = 404 ] && [ "$hook" = "200 deny" ] && [ "$ing" = 404 ]; then
    ok 7c "/internal/edge/broker/user: 404 on the public port, served on the dedicated port $HOOK_PORT only" \
      "API port 8080 → $pub_code; Ingress https://$HOST → $ing; port $HOOK_PORT (platform network) → '$hook'"
  else ko 7c "Dedicated hook port" "8080 → $pub_code; Ingress → $ing; :$HOOK_PORT → [$hook]"; fi

  # ---- 8. explicit refusals at run creation
  local J_SPARK J_ID ID c_spark c_id
  J_SPARK="$(job_create '{"name":"edge-e2e-spark","description":"dev/devices/edge-bench/e2e.sh","max_retries":0,"options":{"type":"spark","instance_type":"Standard_Development_D0_v1"}}')"
  c_spark="$(run_create "$J_SPARK" "$D")"; local e_spark; e_spark="$(err)"
  call POST /identities "$V.identity+json" '{"name":"edge-e2e-identity","description":"dev/devices/edge-bench/e2e.sh"}' >/dev/null
  ID="$(body | jq -r '.id // empty')"
  J_ID="$(job_create "$(jq -nc --arg i "$ID" '{name: "edge-e2e-identity", description: "dev/devices/edge-bench/e2e.sh", identity_id: $i, max_retries: 0,
          parameters: ["-n", "1", "-r", "1", "pass"], options: {type: "python", module: "timeit", instance_type: "Standard_Development_D0_v1"}}')")"
  c_id="$(run_create "$J_ID" "$D")"; local e_id; e_id="$(err)"
  if [ "$c_spark" = 400 ] && [[ "$e_spark" == DEVICE_JOB_TYPE_UNSUPPORTED* ]] && [ "$c_id" = 400 ] && [[ "$e_id" == DEVICE_IDENTITY_UNSUPPORTED* ]]; then
    ok 8 "Explicit refusals: unsupported type, identity" "spark → 400 ${e_spark:0:90}; python + identity_id → 400 ${e_id:0:90}"
  else ko 8 "Explicit refusals" "spark (job ${J_SPARK:-not created}) → $c_spark $e_spark; identity (job ${J_ID:-not created}, identity ${ID:-?}) → $c_id $e_id"; fi

  echo
  log "graal-api log: $(docker logs "$API" 2>&1 | grep -c -E ' ERROR ' || true) ERROR line(s); agent: $(agent_logs | grep -c '"level": *"ERROR"' || true) ERROR"
}

# ============================================================================================ main
KEEP=0; CMD=all
for a in "$@"; do
  case "$a" in
    --keep) KEEP=1 ;;
    up|test|down|all) CMD=$a ;;
    -h|--help) sed -n '2,13p' "$0"; exit 0 ;;
    *) die "unknown argument: $a" ;;
  esac
done

case "$CMD" in
  up) cmd_up ;;
  down) cmd_down ;;
  test) cmd_test; exit $((FAILURES > 0)) ;;
  all)
    [ "$KEEP" -eq 1 ] || trap cmd_down EXIT
    cmd_up
    cmd_test
    echo
    if [ "$FAILURES" -eq 0 ]; then log "e2e edge: all is GREEN"; else log "e2e edge: $FAILURES RED line(s)"; fi
    exit $((FAILURES > 0)) ;;
esac
