#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# The WHOLE of graal on the workstation, in one command, with Docker only.
#
#   dev/up.sh            dependencies + Keycloak bootstrap + build + startup + check
#   dev/up.sh --no-build does not rebuild the images (graal-api:compose, graal-console:compose…)
#   dev/up.sh --down     stops everything (the volumes stay: databases, realm, S3 objects)
#   dev/up.sh --reset    stops everything AND deletes the volumes (loses databases, realm, S3; dev/.env
#                        secrets kept)
#
# Prerequisites: Docker (engine ≥ 24 with compose v2 and BuildKit), bash ≥ 4 (macOS: the Homebrew one),
# curl, jq, openssl.
# No JDK, Maven, Node, pnpm, helm or k3d: the API, the console and the low-code engine are
# COMPILED in their image (dev/app/*.Dockerfile, lowcode/Dockerfile).
#
# What it brings up (dev/compose.yaml, `app` profile):
#   Postgres, Keycloak (realm `admin`), SeaweedFS (S3), Mailpit, graal-api, low-code, console,
#   and an nginx gateway that plays the chart's Ingress: http://localhost:${GRAAL_APP_PORT:-8090}.
# What it does NOT bring up: Kubernetes. Runs, workspaces and managed warehouses need k3d
# (dev/k3d/up.sh) and dev/api-image.sh — see dev/CLAUDE.md.
#
# Corporate proxy that intercepts TLS: GRAAL_BUILD_CA_FILE=<PEM of its CA> in dev/.env.
# Idempotent: can be rerun without damage; the secrets already in dev/.env are reused.
# On the SHARED workstation (lock rule, dev/CLAUDE.md): dev/lock.sh heavy+stack-a 45m -- dev/up.sh
set -euo pipefail
# shellcheck source=lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/lib/common.sh"

BUILD=1; MODE=up
for arg in "$@"; do
  case "$arg" in
    --no-build) BUILD=0 ;;
    --down) MODE=down ;;
    --reset) MODE=reset ;;
    -h|--help) sed -n '2,22p' "$0"; exit 0 ;;
    *) die "unknown argument: $arg (see --help)" ;;
  esac
done

need docker curl jq openssl
docker compose version >/dev/null 2>&1 || die "docker compose v2 not found ('docker compose' plugin, not the old docker-compose)"
docker info >/dev/null 2>&1 || die "the Docker daemon does not respond (Docker Desktop started? user in the docker group?)"

app() { compose --profile app "$@"; }

case "$MODE" in
  down)  app down; log "stack stopped (volumes kept)"; exit 0 ;;
  reset) app down -v; log "stack stopped, volumes deleted (dev/.env kept)"; exit 0 ;;
esac

APP_PORT="$(setting GRAAL_APP_PORT 8090)"
API_PORT="$(setting GRAAL_APP_API_PORT 8080)"
APP_URL="http://localhost:$APP_PORT"

# ── 0. Ports: we refuse rather than overwrite (dev/CLAUDE.md, "Ports") ───────────────────────────
# A port already held by a container of THIS project is normal (rerun); held by something else, we
# stop and say which dev/.env variable moves it. Test with a bash TCP connection
# (`/dev/tcp`), not with `ss`: absent from many workstations (and from macOS), it made the check silent.
free_port() { # <port> <variable>
  local port="$1" var="$2"
  # On 127.0.0.1, a connection succeeds or is refused immediately: no need for `timeout`.
  bash -c "exec 3<>/dev/tcp/127.0.0.1/$port" 2>/dev/null || return 0
  grep -q ":$port->" <<<"$(docker ps --filter label=com.docker.compose.project=graal-dev --format '{{.Ports}}')" && return 0
  die "port $port already taken by another service of the workstation — set $var=<other port> in dev/.env (template: dev/.env.example)"
}
free_port "$(setting GRAAL_PG_PORT 5432)" GRAAL_PG_PORT
free_port "$(setting GRAAL_KC_PORT 8089)" GRAAL_KC_PORT
free_port "$(setting GRAAL_S3_PORT 8333)" GRAAL_S3_PORT
free_port "$(setting GRAAL_MAILPIT_UI_PORT 8025)" GRAAL_MAILPIT_UI_PORT
free_port "$(setting GRAAL_MAILPIT_SMTP_PORT 1025)" GRAAL_MAILPIT_SMTP_PORT
free_port "$APP_PORT" GRAAL_APP_PORT
free_port "$API_PORT" GRAAL_APP_API_PORT

# ── 1. Dependencies ───────────────────────────────────────────────────────────────────────────────
log "dependencies (Postgres, Keycloak, SeaweedFS, Mailpit)…"
compose up -d --wait

# ── 2. Keycloak: secrets, platform-admin password, console origin → dev/.env ─────────────────────
# --direct-grants: seed, smoke test and MCP take a user token without a browser (DEV ONLY).
"$DEV_DIR/keycloak/bootstrap.sh" --direct-grants

# ── 3. The two keys graal-api requires at startup, created ONCE ─────────────────────────────────
# GRAAL_SECRETS_SALT_KEY seals the tenants' secrets (ADR 0015): regenerating it makes
# everything that was sealed unreadable. Same rule as dev/api-image.sh, same location: dev/.env.
if [ -z "$(env_get GRAAL_SECRETS_SALT_KEY)" ]; then
  env_set GRAAL_SECRETS_SALT_KEY "$(openssl rand -hex 16)"
  log "encryption salt generated once → dev/.env (GRAAL_SECRETS_SALT_KEY)"
fi
if [ -z "$(env_get GRAAL_ALTCHA_HMAC_KEY)" ]; then
  env_set GRAAL_ALTCHA_HMAC_KEY "$(openssl rand -hex 32)"
  log "ALTCHA challenge key generated once → dev/.env (GRAAL_ALTCHA_HMAC_KEY)"
fi

# ── 4. graal: build (first pass: a few minutes, then the Maven/pnpm cache is used) ──────────────
if [ "$BUILD" -eq 1 ]; then
  # Corporate proxy that intercepts TLS: its CA, passed to the builds as a secret (dev/compose.yaml,
  # `build_ca`). An environment variable is capped at 128 KiB on Linux: the proxy CA alone,
  # not a full CA bundle (~200 KiB).
  CA_FILE="$(setting GRAAL_BUILD_CA_FILE "")"
  if [ -n "$CA_FILE" ]; then
    [ -r "$CA_FILE" ] || die "GRAAL_BUILD_CA_FILE=$CA_FILE unreadable"
    grep -q 'BEGIN CERTIFICATE' "$CA_FILE" || die "GRAAL_BUILD_CA_FILE=$CA_FILE is not a PEM of certificates"
    [ "$(wc -c < "$CA_FILE")" -le 100000 ] \
      || die "GRAAL_BUILD_CA_FILE=$CA_FILE exceeds 100 KB: put only the proxy CA in it, not a full bundle"
    GRAAL_BUILD_CA="$(cat "$CA_FILE")"; export GRAAL_BUILD_CA
    # BuildKit does not hash the content of a secret: the fingerprint, for its part, invalidates the CA layer.
    GRAAL_BUILD_CA_SHA="$(sha256sum < "$CA_FILE" | cut -d' ' -f1)"; export GRAAL_BUILD_CA_SHA
    log "additional TLS CA for the builds: $CA_FILE ($(grep -c 'BEGIN CERTIFICATE' "$CA_FILE") certificate(s))"
  fi
  log "building the graal-api, graal-lowcode, graal-console images (the first build downloads the dependencies)…"
  app build
fi
log "starting graal (first startup: Liquibase migrations of the 10 schemas)…"
if ! app up -d --wait --wait-timeout 600; then
  app ps -a
  app logs --tail 60 api
  die "graal is not ready — container state and API log above (docker compose -f dev/compose.yaml --profile app logs <service>)"
fi
# `--wait` is not enough when the API or the console are RE-CREATED (image rebuilt): the gateway,
# for its part, did not move and stays "healthy" on its earlier probes, so `--wait` returns while
# the new containers are starting (measured on 2026-11-04: check (b) red, API ready 20 s
# later). So we wait for what a user would see: the chart's readiness on the API port (the
# gateway does not route the actuator) AND the console served through the gateway.
# The gateway is restarted at every pass (nginx, ~1 s): a change to dev/app/gateway.conf
# is only reread at nginx startup, and `up` does not re-create a container for the CONTENT of a
# mounted file. Without this, a workstation that pulls a gateway fix keeps the old configuration.
app restart gateway >/dev/null
ready() {
  [ "$(curl -s -o /dev/null -w '%{http_code}' --max-time 3 "http://localhost:$API_PORT/actuator/health/readiness" || true)" = 200 ] \
    && grep -qi '<html' <<<"$(curl -sf --max-time 3 "$APP_URL/" || true)"
}
for _ in $(seq 1 150); do ready && break; sleep 2; done
ready || {
  app ps -a
  app logs --tail 40 api
  app logs --tail 20 gateway
  die "API (readiness) or console (through the gateway) not ready after 300 s — logs above"
}

# ── 5. Checks: what a user does, not a container "up" ────────────────────────────────────────────
# Bodies read into a variable then tested: `curl | grep -q` under `pipefail` fails at random
# (grep exits at the first match, curl takes a SIGPIPE).
# (a) the console is served by the gateway, with its runtime configuration;
body="$(curl -sf --max-time 5 "$APP_URL/" || true)"
grep -qi '<html' <<<"$body" || die "the gateway does not serve the console on $APP_URL/"
body="$(curl -sf --max-time 5 "$APP_URL/env.js" || true)"
grep -qF "oidcBaseUrl: '$(kc_url)'" <<<"$body" || die "the console's env.js does not point to $(kc_url)"
# (b) the login page finds the realm of the platform tenant (public route);
body="$(curl -sf --max-time 10 "$APP_URL/api/v1/tenants/graal-admin?attribute=realm" || true)"
grep -q admin <<<"$body" \
  || die "GET /api/v1/tenants/graal-admin?attribute=realm does not return the 'admin' realm through the gateway"
# (c) a REAL user token (platform-admin) opens a private route through the gateway.
TOKEN="$(user_token admin graal-ui platform-admin "$(env_get PLATFORM_ADMIN_PASSWORD)")"
[ -n "$TOKEN" ] || die "no token for admin/platform-admin (dev/keycloak/bootstrap.sh --direct-grants?)"
code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 -H "Authorization: Bearer $TOKEN" \
  -H 'X-Tenant: graal-admin' -H 'Accept: application/vnd.graal.systems.v1.tenant+json' "$APP_URL/api/v1/tenants")"
[ "$code" = 200 ] || die "GET /api/v1/tenants as platform-admin → $code (expected 200)"
log "ok  console served, realm resolved, platform-admin token accepted (GET /api/v1/tenants → 200)"

cat <<EOF

${C_GREEN}graal is ready.${C_OFF}
  Console      $APP_URL
  Sign-in      user ${C_BOLD}platform-admin${C_OFF}, password: grep PLATFORM_ADMIN_PASSWORD dev/.env
  API          http://localhost:$API_PORT/api/v1   (actuator : /actuator/health)
  Keycloak     $(kc_url)/admin   (master realm admin: KC_ADMIN_USER / KC_ADMIN_PASSWORD, default admin/admin)
  Courriels    http://localhost:$(setting GRAAL_MAILPIT_UI_PORT 8025)
  Logs     docker compose -f dev/compose.yaml --profile app logs -f api
  Checks       dev/smoke/smoke.sh http://localhost:$API_PORT
  Stop         dev/up.sh --down   ·   start from scratch: dev/up.sh --reset
EOF
