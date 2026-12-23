#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Configures the local Keycloak after the import of keycloak/admin-realm.json:
#   - master realm: graal-api-admin client (service account, admin role) for provisioning tenant realms;
#   - admin realm : platform-admin password, secrets of graal-seed / graal-internal / graal-broker;
#   - writes these values to dev/.env (gitignored) then verifies each credential with a real token.
# Idempotent: reuses the values already in dev/.env. An explicit environment variable always wins.
# Usage: dev/keycloak/bootstrap.sh [--rotate] [--direct-grants]
#   --rotate         regenerates everything not provided by the env
#   --direct-grants  DEV ONLY: allows the `password` grant on `admin/graal-ui`, so that the
#                    scripts (seed, smoke, MCP) obtain a USER token (azp=graal-ui) without a
#                    browser. The realm contract (README §3) turns it off on purpose; here it is opened
#                    and said so, and `user_token` of dev/lib/common.sh depends on it.
set -euo pipefail
# shellcheck source=../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../lib/common.sh"

ROTATE=0; DIRECT_GRANTS=0
for arg in "$@"; do
  case "$arg" in
    --rotate) ROTATE=1 ;;
    --direct-grants) DIRECT_GRANTS=1 ;;
    -h|--help) sed -n '2,9p' "$0"; exit 0 ;;
    *) die "unknown argument: $arg (see --help)" ;;
  esac
done

need docker jq curl openssl

REALM="admin"
compose_load
KC_URL="$(kc_url)"

# dev/.env key → (realm, clientId). The names follow the contract of dev/keycloak/README.md.
CLIENT_SECRET_KEYS=(GRAAL_SEED_CLIENT_SECRET GRAAL_INTERNAL_CLIENT_SECRET KEYCLOAK_FEDERATED_CLIENT_SECRET KEYCLOAK_ADMIN_CLIENT_SECRET)
declare -A CLIENT_OF=(
  [GRAAL_SEED_CLIENT_SECRET]="admin graal-seed"
  [GRAAL_INTERNAL_CLIENT_SECRET]="admin graal-internal"
  [KEYCLOAK_FEDERATED_CLIENT_SECRET]="admin graal-broker"
  [KEYCLOAK_ADMIN_CLIENT_SECRET]="master graal-api-admin"
)

# --- kcadm in the container (the admin password does not leave the container env) ---------------
# kcadm's (verbose) stderr is shown only on failure.
KCADM_ERR="$(mktemp)"; trap 'rm -f "$KCADM_ERR"' EXIT
kcadm() {
  if compose exec -T keycloak /opt/keycloak/bin/kcadm.sh "$@" --config /tmp/kcadm.config 2>"$KCADM_ERR"; then return 0; fi
  local rc=$?; grep -v '^[[:space:]]*$' "$KCADM_ERR" >&2 || true; return "$rc"
}

kc_login() {
  compose exec -T keycloak bash -c \
    '/opt/keycloak/bin/kcadm.sh config credentials --config /tmp/kcadm.config --server "$KC_HOSTNAME" \
       --realm master --user "$KC_BOOTSTRAP_ADMIN_USERNAME" --password "$KC_BOOTSTRAP_ADMIN_PASSWORD"' >/dev/null 2>&1 \
    || die "kcadm login refused (KC_ADMIN_USER/KC_ADMIN_PASSWORD changed after the 1st startup? see dev/CLAUDE.md)"
}

client_uuid() { # <realm> <clientId> → internal id (empty if absent)
  kcadm get clients -r "$1" -q "clientId=$2" --fields id,clientId | jq -r --arg c "$2" '.[] | select(.clientId == $c) | .id'
}

# Wanted value: explicit env > dev/.env (except --rotate) > random.
resolve() {
  local key=$1 value="${!1:-}"
  if [ -z "$value" ] && [ "$ROTATE" -eq 0 ]; then value="$(env_get "$key")"; fi
  [ -n "$value" ] || value="$(openssl rand -hex 24)"
  printf '%s' "$value"
}

wait_keycloak() {
  local _
  for _ in $(seq 1 90); do
    if curl -sf --max-time 3 "$KC_URL/realms/$REALM/.well-known/openid-configuration" >/dev/null 2>&1; then return 0; fi
    sleep 2
  done
  die "Keycloak does not respond on $KC_URL/realms/$REALM (docker compose -f dev/compose.yaml up -d --wait?)"
}

ensure_master_admin_client() {
  if [ -z "$(client_uuid master graal-api-admin)" ]; then
    log "master realm: creating the graal-api-admin client"
    kcadm create clients -r master -f - >/dev/null <<'JSON'
{
  "clientId": "graal-api-admin",
  "name": "graal-api — provisioning Keycloak (dev)",
  "description": "Service account of graal-api for the Keycloak admin API: creation/deletion of tenant realms, clients, IdPs, users. Admin role of the master realm (dev only: to be restricted in prod).",
  "enabled": true,
  "protocol": "openid-connect",
  "publicClient": false,
  "clientAuthenticatorType": "client-secret",
  "standardFlowEnabled": false,
  "implicitFlowEnabled": false,
  "directAccessGrantsEnabled": false,
  "serviceAccountsEnabled": true,
  "attributes": { "client_credentials.use_refresh_token": "false" }
}
JSON
  fi
  kcadm add-roles -r master --uusername service-account-graal-api-admin --rolename admin >/dev/null
}

ensure_realm_roles() { # catch-up if the realm was modified by hand after import
  local sa
  for sa in service-account-graal-seed service-account-graal-internal; do
    kcadm add-roles -r "$REALM" --uusername "$sa" --rolename platform-admin >/dev/null
  done
  kcadm add-roles -r "$REALM" --uusername platform-admin --rolename platform-admin >/dev/null
}

set_client_secret() { # <realm> <clientId> <secret>
  local realm=$1 client=$2 secret=$3 id got
  id="$(client_uuid "$realm" "$client")"
  [ -n "$id" ] || die "client $client missing from realm $realm (realm imported? see dev/keycloak/README.md)"
  # --merge: GET + merge + PUT (without it, -f would replace the client representation).
  jq -nc --arg s "$secret" '{secret: $s}' | kcadm update "clients/$id" -r "$realm" -f - --merge >/dev/null
  got="$(kcadm get "clients/$id/client-secret" -r "$realm" | jq -r '.value')"
  [ "$got" = "$secret" ] || die "the secret of client $realm/$client was not applied"
}

# DEV ONLY (see --direct-grants). A user token only exists with `azp=graal-ui`:
# that is what TenantBasedReactiveAuthenticationManagerResolver looks at to tell a USER from a
# CLIENT — and a CLIENT cannot create a project (MISSING_OWNER). Without a browser, the only way
# is the `password` grant on this public client. Measured on 2026-09-25: with this setting,
# `POST /api/v1/projects` as platform-admin returns 201 on `localhost:8080`.
enable_direct_grants() { # <realm> <clientId>
  local id
  id="$(client_uuid "$1" "$2")"
  [ -n "$id" ] || die "client $2 missing from realm $1"
  printf '{"directAccessGrantsEnabled": true}' | kcadm update "clients/$id" -r "$1" -f - --merge >/dev/null
  log "password grant opened on $1/$2 (DEV ONLY, --direct-grants)"
}

# The console of the "all-in-one" compose stack (`app` profile, gateway on GRAAL_APP_PORT) is
# a SECOND origin of `graal-ui`, next to GRAAL_CONSOLE_URL (Vite, 5173) which the imported realm
# already carries. Set here and not in admin-realm.json: `--import-realm` only imports the ABSENT
# realms, an existing volume would never receive it. Addition only (nothing is removed), idempotent.
# The `attributes` are sent back IN FULL: we do not bet on the depth of kcadm's `--merge`
# (otherwise the client's `S256` PKCE could go away with it).
ensure_ui_origin() { # <realm> <clientId> <origin>
  local id want got
  id="$(client_uuid "$1" "$2")"
  [ -n "$id" ] || die "client $2 missing from realm $1"
  want="$(kcadm get "clients/$id" -r "$1" | jq -c --arg o "$3" '{
      redirectUris: (((.redirectUris // []) + [$o + "/*"]) | unique),
      webOrigins:   (((.webOrigins // []) + [$o]) | unique),
      attributes:   ((.attributes // {}) + {"post.logout.redirect.uris":
        ((((.attributes["post.logout.redirect.uris"] // "") | split("##") | map(select(. != ""))) + [$o + "/*"]) | unique | join("##"))})
    }')"
  printf '%s' "$want" | kcadm update "clients/$id" -r "$1" -f - --merge >/dev/null
  got="$(kcadm get "clients/$id" -r "$1")"
  jq -e --arg o "$3" '(.redirectUris | index($o + "/*")) and (.webOrigins | index($o))
      and (.attributes["pkce.code.challenge.method"] == "S256")' <<<"$got" >/dev/null \
    || die "origin $3 not set on $1/$2 (or PKCE lost)"
  log "origin $3 allowed on $1/$2 (console of the compose stack)"
}

# The "graal" login theme (web/tools/keycloak-theme, mounted by the compose). Set here because
# `--import-realm` only imports the ABSENT realms: a `loginTheme` added to admin-realm.json after
# the first startup would never be read. Idempotent.
ensure_login_theme() { # <realm> <theme>
  printf '{"loginTheme":"%s"}' "$2" | kcadm update "realms/$1" -f - --merge >/dev/null
  [ "$(kcadm get "realms/$1" --fields loginTheme | jq -r '.loginTheme')" = "$2" ] || die "loginTheme=$2 not applied on $1"
  log "login theme $2 set on realm $1"
}

set_platform_admin_password() { # <password>
  local uid
  uid="$(kcadm get users -r "$REALM" -q username=platform-admin -q exact=true --fields id | jq -r '.[0].id // empty')"
  [ -n "$uid" ] || die "platform-admin user missing from realm $REALM"
  jq -nc --arg p "$1" '{type: "password", value: $p, temporary: false}' \
    | kcadm update "users/$uid/reset-password" -r "$REALM" -f - >/dev/null
}

# --- verifications with real tokens ----------------------------------------------------------
verify() {
  local tok payload
  tok="$(client_credentials_token "$REALM" graal-seed "$1")"
  [ -n "$tok" ] || die "graal-seed: no client_credentials token"
  payload="$(jwt_payload "$tok")"
  jq -e --arg iss "$KC_URL/realms/$REALM" '.iss == $iss and .azp == "graal-seed" and (.realm_access.roles | index("platform-admin"))' \
    <<<"$payload" >/dev/null || die "graal-seed: unexpected token ($(jq -c '{iss, azp, roles: .realm_access.roles}' <<<"$payload"))"
  log "ok  graal-seed      → client_credentials token (iss=$KC_URL/realms/$REALM, role platform-admin)"

  tok="$(client_credentials_token "$REALM" graal-internal "$2")"
  [ -n "$tok" ] || die "graal-internal: no client_credentials token"
  log "ok  graal-internal  → client_credentials token"

  tok="$(client_credentials_token master graal-api-admin "$3")"
  [ -n "$tok" ] || die "graal-api-admin: no client_credentials token (master realm)"
  curl -sf --max-time 10 -H "Authorization: Bearer $tok" "$KC_URL/admin/realms/$REALM" >/dev/null \
    || die "graal-api-admin: the Keycloak admin API refuses the token (admin role of the master realm?)"
  log "ok  graal-api-admin → master token + read of /admin/realms/$REALM"

  # admin-cli (default public client of each realm) only serves to validate the password.
  tok="$(printf '%s' "$4" | curl -sS --max-time 10 -X POST "$KC_URL/realms/$REALM/protocol/openid-connect/token" \
      --data-urlencode grant_type=password --data-urlencode client_id=admin-cli \
      --data-urlencode username=platform-admin --data-urlencode "password@-" | jq -r '.access_token // empty')"
  [ -n "$tok" ] || die "platform-admin: password refused"
  log "ok  platform-admin  → valid password (password grant via admin-cli)"
}

main() {
  log "Keycloak : $KC_URL"
  wait_keycloak
  kc_login
  ensure_master_admin_client
  ensure_realm_roles

  local key realm client secret
  for key in "${CLIENT_SECRET_KEYS[@]}"; do
    read -r realm client <<<"${CLIENT_OF[$key]}"
    secret="$(resolve "$key")"
    set_client_secret "$realm" "$client" "$secret"
    env_set "$key" "$secret"
    log "secret $realm/$client → dev/.env ($key)"
  done

  local pw
  pw="$(resolve PLATFORM_ADMIN_PASSWORD)"
  set_platform_admin_password "$pw"
  env_set PLATFORM_ADMIN_PASSWORD "$pw"
  log "admin/platform-admin password → dev/.env (PLATFORM_ADMIN_PASSWORD)"
  [ "$DIRECT_GRANTS" -eq 0 ] || enable_direct_grants "$REALM" graal-ui
  ensure_login_theme "$REALM" graal
  ensure_ui_origin "$REALM" graal-ui "http://localhost:$(setting GRAAL_APP_PORT 8090)"

  # Identity of the master realm admin: it is the `keycloak.admin.*` path (admin-cli + password
  # grant) that the legacy backend uses to provision tenant realms. Values taken from
  # the compose config, therefore already validated by kc_login above.
  env_set KEYCLOAK_ADMIN_USERNAME "$(cfg '.services.keycloak.environment.KC_BOOTSTRAP_ADMIN_USERNAME')"
  env_set KEYCLOAK_ADMIN_PASSWORD "$(cfg '.services.keycloak.environment.KC_BOOTSTRAP_ADMIN_PASSWORD')"

  # Non-secret values: dev/.env is self-sufficient to start graal-api
  # (`set -a; . dev/.env; set +a`). Mapping to the properties: dev/keycloak/README.md.
  env_set KEYCLOAK_URL "$KC_URL"                       # keycloak.auth-endpoint
  env_set KEYCLOAK_URL_INTERNAL "$(kc_url_internal)"   # keycloak.auth-endpoint-internal (from k3d)
  env_set KEYCLOAK_ISSUERS "$KC_URL"                   # keycloak.issuers (KC_HOSTNAME frozen l'iss)
  env_set KEYCLOAK_ADMIN_REALM master                  # keycloak.admin.realm
  env_set KEYCLOAK_ADMIN_CLIENT_ID admin-cli           # keycloak.admin.client-id (grant password)
  env_set KEYCLOAK_ADMIN_SERVICE_CLIENT_ID graal-api-admin
  env_set KEYCLOAK_UI_CLIENT_ID graal-ui               # keycloak.ui-client-id
  env_set KEYCLOAK_PROXY_CLIENT_ID proxy               # keycloak.proxy-client-id
  env_set KEYCLOAK_FEDERATED_CLIENT_ID graal-broker    # keycloak.federated-client-id
  env_set GRAAL_ADMIN_REALM "$REALM"
  env_set GRAAL_SEED_CLIENT_ID graal-seed
  env_set GRAAL_INTERNAL_CLIENT_ID graal-internal      # internal.client-id
  env_set INTERNAL_ACCESS_TOKEN_URI "$KC_URL/realms/$REALM/protocol/openid-connect/token"

  verify "$(env_get GRAAL_SEED_CLIENT_SECRET)" "$(env_get GRAAL_INTERNAL_CLIENT_SECRET)" \
         "$(env_get KEYCLOAK_ADMIN_CLIENT_SECRET)" "$(env_get PLATFORM_ADMIN_PASSWORD)"
  printf '%s\n' "${C_GREEN}Keycloak bootstrap OK${C_OFF} — secrets in dev/.env (never in git)."
}

main
