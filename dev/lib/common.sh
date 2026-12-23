# SPDX-License-Identifier: Apache-2.0
# shellcheck shell=bash
# shellcheck disable=SC2034  # constants and color codes consumed by the scripts that source this file
# Shared functions of the dev/ scripts (to source, not to execute).
# Source of truth of non-secret values: `docker compose config` (compose.yaml + dev/.env).
# Generated secrets (Keycloak bootstrap): dev/.env, read key by key (never sourced).

DEV_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
REPO_ROOT="$(cd "$DEV_DIR/.." && pwd)"
COMPOSE_FILE="$DEV_DIR/compose.yaml"
# ┌─ `dev/.env` LIVES IN THE MAIN CLONE, NOT IN A WORKTREE ──────────────────────────────────────┐
# │ It is gitignored: a `git worktree add` therefore takes no copy of it, and any script         │
# │ run from a worktree believes the secrets do not exist. Symptom measured on                   │
# │ 2026-09-26: "GRAAL_INTERNAL_CLIENT_SECRET absent de dev/.env → dev/keycloak/bootstrap.sh"    │
# │ although the secret is there, next door — and replaying the bootstrap from the worktree      │
# │ would have ROTATED the secrets under the feet of the other workstreams.                      │
# │                                                                                              │
# │ So we fall back to the `dev/.env` of the main clone when the worktree's does not exist.      │
# │ `GRAAL_DEV_ENV` forces the path for whoever wants an environment of their own.               │
# └──────────────────────────────────────────────────────────────────────────────────────────────┘
ENV_FILE="${GRAAL_DEV_ENV:-$DEV_DIR/.env}"
if [ ! -f "$ENV_FILE" ] && [ -z "${GRAAL_DEV_ENV:-}" ]; then
  _principal="$(git -C "$DEV_DIR" rev-parse --path-format=absolute --git-common-dir 2>/dev/null)"
  _principal="${_principal%/.git}"
  if [ -n "$_principal" ] && [ -f "$_principal/dev/.env" ]; then
    ENV_FILE="$_principal/dev/.env"
  fi
fi
# ┌─ THE OPERATOR'S PROFILE LIVES IN THEIR DEPLOYMENT REPOSITORY (2026-12-06) ───────────────────┐
# │ `deploy/<chart>/values-{dev,prod,demo-source}.yaml` and the ArgoCD enrollment are no         │
# │ longer in this repository: `GRAAL_OPERATOR_DIR`, by default `../lacydon-deploy` next to    │
# │ the clone (or next to the main clone, from a worktree), same `deploy/<chart>/…` tree.        │
# └──────────────────────────────────────────────────────────────────────────────────────────────┘
OPERATOR_DIR="${GRAAL_OPERATOR_DIR:-$REPO_ROOT/../lacydon-deploy}"
if [ ! -d "$OPERATOR_DIR" ] && [ -z "${GRAAL_OPERATOR_DIR:-}" ]; then
  _principal="$(git -C "$DEV_DIR" rev-parse --path-format=absolute --git-common-dir 2>/dev/null)"
  _principal="${_principal%/.git}"
  if [ -n "$_principal" ] && [ -d "$_principal/../lacydon-deploy" ]; then
    OPERATOR_DIR="$_principal/../lacydon-deploy"
  fi
fi
OPERATOR_DIR="$(cd "$OPERATOR_DIR" 2>/dev/null && pwd || printf '%s' "$OPERATOR_DIR")"
export GRAAL_OPERATOR_DIR="$OPERATOR_DIR"
K3D_CLUSTER="graal"
K3D_CONTEXT="k3d-graal"

if [ -t 1 ] && [ -z "${NO_COLOR:-}" ]; then
  C_RED=$'\033[31m'; C_GREEN=$'\033[32m'; C_YELLOW=$'\033[33m'; C_DIM=$'\033[2m'; C_BOLD=$'\033[1m'; C_OFF=$'\033[0m'
else
  C_RED=""; C_GREEN=""; C_YELLOW=""; C_DIM=""; C_BOLD=""; C_OFF=""
fi

log()  { printf '%s\n' "${C_DIM}[$(basename "$0")]${C_OFF} $*" >&2; }
warn() { printf '%s\n' "${C_YELLOW}[$(basename "$0")] WARNING:${C_OFF} $*" >&2; }
die()  { printf '%s\n' "${C_RED}[$(basename "$0")] FAILED:${C_OFF} $*" >&2; exit 1; }

# Path of a file of the operator's profile: `operator_values <chart> <file>`.
# Missing → message and code 1; the caller writes `X="$(operator_values graal values-dev.yaml)" || exit 1`.
operator_values() {
  local f="$OPERATOR_DIR/deploy/$1/$2"
  if [ ! -f "$f" ]; then
    printf '%s\n' "${C_RED}[$(basename "$0")] FAILED:${C_OFF} operator's profile not found: $f (GRAAL_OPERATOR_DIR, by default ../lacydon-deploy next to the clone)" >&2
    return 1
  fi
  printf '%s\n' "$f"
}

# Locks of the shared workstation (dev/lock.sh, rule of 2026-10-04): a script that requires one
# WARNS if it runs without it — it never takes it itself (a child taking its parent's lock
# again would wait for it forever).
#   wait_for_lock heavy    # Maven verify, docker build
#   wait_for_lock stack-a   # seed, up.sh, checks that read or modify stack A or k3d
wait_for_lock() {
  case "$1" in
    heavy) [ "${GRAAL_HEAVY_LOCK:-}" = 1 ] || warn "without the heavy lock — run with: dev/lock.sh heavy <duration> -- $0 …" ;;
    stack-a) [ "${GRAAL_STACK_A_LOCK:-}" = 1 ] || warn "without the stack-a lock — run with: dev/lock.sh stack-a <duration> -- $0 …" ;;
  esac
}
need() { local c; for c in "$@"; do command -v "$c" >/dev/null 2>&1 || die "required command not found: $c"; done; }

compose() { docker compose -f "$COMPOSE_FILE" "$@"; }

# Resolved compose config (defaults + dev/.env), cached for the duration of the script.
# Call compose_load once in the main shell: the $(cfg …) calls run in a subshell
# and cannot fill the cache themselves.
_COMPOSE_JSON=""
compose_load() { _COMPOSE_JSON="$(compose config --format json)" || die "docker compose config failed"; }
compose_json() {
  if [ -z "$_COMPOSE_JSON" ]; then
    _COMPOSE_JSON="$(compose config --format json)" || die "docker compose config failed"
  fi
  printf '%s' "$_COMPOSE_JSON"
}
# cfg <expression jq>  ex. cfg '.services.keycloak.environment.KC_HOSTNAME'
cfg() { compose_json | jq -er "$1" || die "value missing from the compose config: $1"; }
# published_port <service> <port container>
published_port() { cfg ".services.\"$1\".ports[] | select(.target == $2) | .published"; }

# dev/.env: read/write key by key (simple values, without spaces or quotes).
env_get() {
  [ -f "$ENV_FILE" ] || return 0
  sed -n "s/^$1=//p" "$ENV_FILE" | tail -n 1
}
env_set() {
  local key=$1 value=$2 tmp
  [[ "$value" =~ ^[A-Za-z0-9._:/@+=,-]*$ ]] || die "unsupported value for $key (allowed characters: A-Z a-z 0-9 . _ : / @ + = , -)"
  if [ ! -f "$ENV_FILE" ]; then
    ( umask 077; printf '# dev/.env: LOCAL values (gitignored). Template: dev/.env.example.\n' > "$ENV_FILE" )
  fi
  tmp="$(mktemp "$ENV_FILE.XXXXXX")"
  if grep -q "^$key=" "$ENV_FILE"; then
    awk -v k="$key" -v v="$value" 'index($0, k "=") == 1 { print k "=" v; next } { print }' "$ENV_FILE" > "$tmp"
  else
    cat "$ENV_FILE" > "$tmp"
    printf '%s=%s\n' "$key" "$value" >> "$tmp"
  fi
  chmod 600 "$tmp"
  # ⚠️ `mv` REPLACED a symbolic link with a file: a worktree pointing `dev/.env` to
  # that of the main clone (the instruction for parallel workstreams) received a COPY, and the added
  # keys never reached the shared file — measured on 2026-09-30 with the TRINO_* keys
  # of `platform/up.sh`. So we write THROUGH the link (`cat >`), its target keeps its permissions.
  if [ -L "$ENV_FILE" ]; then
    cat "$tmp" > "$ENV_FILE" && rm -f "$tmp"
  else
    mv "$tmp" "$ENV_FILE"
  fi
}

# Keycloak base URL as seen by the host AND by Keycloak itself (same port inside/outside).
kc_url() { cfg '.services.keycloak.environment.KC_HOSTNAME'; }

# The same services seen from a pod of the k3d cluster: k3d injects host.k3d.internal into CoreDNS.
kc_url_internal() { printf 'http://host.k3d.internal:%s' "$(published_port keycloak "$(cfg '.services.keycloak.environment.KC_HTTP_PORT')")"; }
s3_url_internal() { printf 'http://host.k3d.internal:%s' "$(published_port seaweedfs 8333)"; }

# host_gateway_ip <network>: the IP that, from a container of <network>, reaches the published ports of
# the host. Docker Linux: the network gateway. Docker Desktop (observed on 2026-10-21, 27.5.1
# under WSL): the gateway (172.x.0.1) does NOT relay published ports; only the
# `host-gateway` IP (192.168.65.254) does — the prepare-s3 init container of a run timed out on S3.
host_gateway_ip() {
  local net="$1"
  if [ "$(docker info --format '{{.OperatingSystem}}' 2>/dev/null)" = "Docker Desktop" ]; then
    docker image inspect busybox:1.37.0 >/dev/null 2>&1 || docker pull -q busybox:1.37.0 >/dev/null
    docker run --rm --network "$net" --add-host graal-host:host-gateway busybox:1.37.0 \
      awk '$2=="graal-host"{print $1; exit}' /etc/hosts
  else
    docker network inspect "$net" -f '{{(index .IPAM.Config 0).Gateway}}'
  fi
}

# setting <key> <default>: explicit environment variable > dev/.env > default.
setting() { local v="${!1:-}"; [ -n "$v" ] || v="$(env_get "$1")"; printf '%s' "${v:-$2}"; }

# Local k3d image registry and image of the check pods: a single default for up.sh and smoke.sh.
registry_port() { setting GRAAL_REGISTRY_PORT 5111; }
CHECK_IMAGE_SRC="busybox:1.37.0"
check_image() { printf 'localhost:%s/%s' "$(registry_port)" "$CHECK_IMAGE_SRC"; }

# Millisecond timestamp. `date +%s%3N` is not portable: uutils-coreutils (Rust, the default of
# some distributions and of WSL) ignores the precision and returns nanoseconds. We start from %s%N
# and truncate, with a fallback to the second if %N is not supported at all.
now_ms() {
  local t
  t="$(date +%s%N 2>/dev/null)"
  case "$t" in
    "" | *[!0-9]*) printf '%s' "$(( $(date +%s) * 1000 ))" ;;
    *) printf '%s' "$(( 10#${t:0:${#t}-6} ))" ;;
  esac
}

# jwt_payload <token>  → JSON of the payload (no signature verification: diagnostics only).
jwt_payload() {
  local p
  p="$(printf '%s' "$1" | cut -d. -f2 | tr '_-' '/+')"
  case $(( ${#p} % 4 )) in 2) p="$p==";; 3) p="$p=";; esac
  printf '%s' "$p" | base64 -d 2>/dev/null
}

# user_token <realm> <client_id> <username> <password>  → USER access_token (empty on failure)
# `password` grant: only exists if the client allows it (dev/keycloak/bootstrap.sh --direct-grants
# for `admin/graal-ui`; GRAAL_KEYCLOAK_UI_DIRECT_ACCESS_GRANTS=true on the API side for tenant realms).
# The password goes through stdin, never in the process list.
user_token() {
  printf '%s' "$4" | curl -sS --max-time 10 -X POST "$(kc_url)/realms/$1/protocol/openid-connect/token" \
    --data-urlencode grant_type=password \
    --data-urlencode "client_id=$2" \
    --data-urlencode "username=$3" \
    --data-urlencode "password@-" | jq -r '.access_token // empty'
}

# client_credentials_token <realm> <client_id> <client_secret>  → access_token (empty on failure)
# The secret goes through stdin (not in the process list).
client_credentials_token() {
  printf '%s' "$3" | curl -sS --max-time 10 -X POST "$(kc_url)/realms/$1/protocol/openid-connect/token" \
    --data-urlencode grant_type=client_credentials \
    --data-urlencode "client_id=$2" \
    --data-urlencode "client_secret@-" | jq -r '.access_token // empty'
}

# ── The graal-api ServiceAccount kubeconfig, and why it is often rewritten ────────────────────
# `graal-api` runs OUTSIDE the cluster in the local topology: it drives `graal-run` with an
# SA token, not with a projected token. That token is tied to the UID of the ServiceAccount.
#
# ⚠️ EVERY REDEPLOYMENT OF THE `graal` CHART RE-CREATES THIS ServiceAccount, with ANOTHER uid — so
# it invalidates the token. True for `helm upgrade --install` (dev/k3d/platform/up.sh) as well as for an
# ArgoCD sync (dev/k3d/argocd-test.sh). Symptom, measured on 2026-09-26: smoke checks I8 and P7
# fail on "pod creation refused (graal-api token expired?)" although the Role
# and the RoleBinding are intact.
#
# ⚠️ AND THAT IS NOT ALL: the seed copies this kubeconfig, in base64, INTO the `ce-cluster`
# infrastructure of the demo tenant. Regenerating the file is therefore not enough — the
# infrastructure must also be re-created, otherwise `POST /jobs/{id}/runs` returns 500 with the stale
# token stored in the database. That is why `dev/seed/seed.py --steps infrastructure`
# exists.
#
# ⚠️ WRITTEN IN BLOCK STYLE, ONE LINE PER KEY — never `cluster: {server: …}`. `dev/smoke/smoke.sh`
# rewrites the server address before storing this kubeconfig in the infrastructure, with a
# `sed "s|^\( *server: \).*|…|"`. In flow style, NO line starts with `server: `, the sed
# does not match, the infrastructure leaves with the HOST address, and the graal-api container
# dials 127.0.0.1:6550 — that is, itself. Symptom: `POST /jobs/{id}/runs` returns
# 500 after a timeout (`InterruptedIOException` in `CreateOnlyResourceOperation.create`),
# measured on 2026-09-26 by introducing exactly this defect here.
#
#   write_sa_kubeconfig_lib <context> <path>
write_sa_kubeconfig_lib() {
  local ctx="$1" out="$2" token server ca
  token="$(kubectl --context "$ctx" -n graal create token graal-api --duration=720h 2>/dev/null)" || return 1
  server="$(kubectl --context "$ctx" config view --minify -o jsonpath='{.clusters[0].cluster.server}')"
  ca="$(kubectl --context "$ctx" config view --minify --raw -o jsonpath='{.clusters[0].cluster.certificate-authority-data}')"
  [ -n "$token" ] && [ -n "$server" ] && [ -n "$ca" ] || return 1
  ( umask 077
    cat > "$out" <<EOF
# Token of the graal:graal-api SA (30 d), permissions = Role graal-scheduler on graal-run. Gitignored.
# Rewritten by write_sa_kubeconfig_lib() of dev/lib/common.sh: any redeployment of the chart
# re-creates the ServiceAccount and expires the old token. Remember also to re-create the seed
# infrastructure, which holds a base64 COPY of it.
# ONE LINE PER KEY, never a flow mapping: dev/smoke/smoke.sh rewrites the server with a
# sed anchored on a line that starts with "server: ". See the function's banner.
apiVersion: v1
kind: Config
clusters:
  - name: $ctx
    cluster:
      server: $server
      certificate-authority-data: $ca
users:
  - name: graal-api
    user:
      token: $token
contexts:
  - name: $ctx-graal-api
    context:
      cluster: $ctx
      user: graal-api
      namespace: graal-run
current-context: $ctx-graal-api
EOF
  )
}
