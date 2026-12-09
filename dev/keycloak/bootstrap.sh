#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Configure le Keycloak local après l'import de keycloak/admin-realm.json :
#   - realm master : client graal-api-admin (compte de service, rôle admin) pour le provisioning des realms tenants ;
#   - realm admin  : mot de passe de platform-admin, secrets de graal-seed / graal-internal / graal-broker ;
#   - écrit ces valeurs dans dev/.env (gitignoré) puis vérifie chaque identifiant par un vrai jeton.
# Idempotent : réutilise les valeurs déjà dans dev/.env. Une variable d'environnement explicite gagne toujours.
# Usage : dev/keycloak/bootstrap.sh [--rotate] [--direct-grants]
#   --rotate         régénère tout ce qui n'est pas fourni par l'env
#   --direct-grants  DEV SEULEMENT : autorise le grant `password` sur `admin/graal-ui`, pour que les
#                    scripts (seed, smoke, MCP) obtiennent un jeton d'UTILISATEUR (azp=graal-ui) sans
#                    navigateur. Le contrat du realm (README §3) le coupe à dessein ; ici on l'ouvre
#                    en le disant, et `user_token` de dev/lib/common.sh en dépend.
set -euo pipefail
# shellcheck source=../lib/common.sh
. "$(dirname "${BASH_SOURCE[0]}")/../lib/common.sh"

ROTATE=0; DIRECT_GRANTS=0
for arg in "$@"; do
  case "$arg" in
    --rotate) ROTATE=1 ;;
    --direct-grants) DIRECT_GRANTS=1 ;;
    -h|--help) sed -n '2,9p' "$0"; exit 0 ;;
    *) die "argument inconnu : $arg (voir --help)" ;;
  esac
done

need docker jq curl openssl

REALM="admin"
compose_load
KC_URL="$(kc_url)"

# Clé dev/.env → (realm, clientId). Les noms suivent le contrat de dev/keycloak/README.md.
CLIENT_SECRET_KEYS=(GRAAL_SEED_CLIENT_SECRET GRAAL_INTERNAL_CLIENT_SECRET KEYCLOAK_FEDERATED_CLIENT_SECRET KEYCLOAK_ADMIN_CLIENT_SECRET)
declare -A CLIENT_OF=(
  [GRAAL_SEED_CLIENT_SECRET]="admin graal-seed"
  [GRAAL_INTERNAL_CLIENT_SECRET]="admin graal-internal"
  [KEYCLOAK_FEDERATED_CLIENT_SECRET]="admin graal-broker"
  [KEYCLOAK_ADMIN_CLIENT_SECRET]="master graal-api-admin"
)

# --- kcadm dans le conteneur (le mot de passe admin ne quitte pas l'env du conteneur) ----------
# stderr de kcadm (bavard) affiché seulement en cas d'échec.
KCADM_ERR="$(mktemp)"; trap 'rm -f "$KCADM_ERR"' EXIT
kcadm() {
  if compose exec -T keycloak /opt/keycloak/bin/kcadm.sh "$@" --config /tmp/kcadm.config 2>"$KCADM_ERR"; then return 0; fi
  local rc=$?; grep -v '^[[:space:]]*$' "$KCADM_ERR" >&2 || true; return "$rc"
}

kc_login() {
  compose exec -T keycloak bash -c \
    '/opt/keycloak/bin/kcadm.sh config credentials --config /tmp/kcadm.config --server "$KC_HOSTNAME" \
       --realm master --user "$KC_BOOTSTRAP_ADMIN_USERNAME" --password "$KC_BOOTSTRAP_ADMIN_PASSWORD"' >/dev/null 2>&1 \
    || die "connexion kcadm refusée (KC_ADMIN_USER/KC_ADMIN_PASSWORD modifiés après le 1er démarrage ? cf. dev/CLAUDE.md)"
}

client_uuid() { # <realm> <clientId> → id interne (vide si absent)
  kcadm get clients -r "$1" -q "clientId=$2" --fields id,clientId | jq -r --arg c "$2" '.[] | select(.clientId == $c) | .id'
}

# Valeur voulue : env explicite > dev/.env (sauf --rotate) > aléatoire.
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
  die "Keycloak ne répond pas sur $KC_URL/realms/$REALM (docker compose -f dev/compose.yaml up -d --wait ?)"
}

ensure_master_admin_client() {
  if [ -z "$(client_uuid master graal-api-admin)" ]; then
    log "realm master : création du client graal-api-admin"
    kcadm create clients -r master -f - >/dev/null <<'JSON'
{
  "clientId": "graal-api-admin",
  "name": "graal-api — provisioning Keycloak (dev)",
  "description": "Compte de service de graal-api pour l'API admin Keycloak : création/suppression des realms tenants, clients, IdP, utilisateurs. Rôle admin du realm master (dev uniquement : à restreindre en prod).",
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

ensure_realm_roles() { # rattrapage si le realm a été modifié à la main après import
  local sa
  for sa in service-account-graal-seed service-account-graal-internal; do
    kcadm add-roles -r "$REALM" --uusername "$sa" --rolename platform-admin >/dev/null
  done
  kcadm add-roles -r "$REALM" --uusername platform-admin --rolename platform-admin >/dev/null
}

set_client_secret() { # <realm> <clientId> <secret>
  local realm=$1 client=$2 secret=$3 id got
  id="$(client_uuid "$realm" "$client")"
  [ -n "$id" ] || die "client $client absent du realm $realm (realm importé ? cf. dev/keycloak/README.md)"
  # --merge : GET + fusion + PUT (sans lui, -f remplacerait la représentation du client).
  jq -nc --arg s "$secret" '{secret: $s}' | kcadm update "clients/$id" -r "$realm" -f - --merge >/dev/null
  got="$(kcadm get "clients/$id/client-secret" -r "$realm" | jq -r '.value')"
  [ "$got" = "$secret" ] || die "le secret du client $realm/$client n'a pas été appliqué"
}

# DEV SEULEMENT (cf. --direct-grants). Un jeton d'utilisateur n'existe qu'avec `azp=graal-ui` :
# c'est ce que regarde TenantBasedReactiveAuthenticationManagerResolver pour distinguer un USER d'un
# CLIENT — et un CLIENT ne peut pas creer de projet (MISSING_OWNER). Sans navigateur, la seule voie
# est le grant `password` sur ce client public. Mesure le 2026-09-25 : avec ce reglage,
# `POST /api/v1/projects` en platform-admin rend 201 sur `localhost:8080`.
enable_direct_grants() { # <realm> <clientId>
  local id
  id="$(client_uuid "$1" "$2")"
  [ -n "$id" ] || die "client $2 absent du realm $1"
  printf '{"directAccessGrantsEnabled": true}' | kcadm update "clients/$id" -r "$1" -f - --merge >/dev/null
  log "grant password ouvert sur $1/$2 (DEV SEULEMENT, --direct-grants)"
}

# La console de la pile compose « tout-en-un » (profil `app`, passerelle sur GRAAL_APP_PORT) est
# une SECONDE origine de `graal-ui`, à côté de GRAAL_CONSOLE_URL (Vite, 5173) que le realm importé
# porte déjà. Posée ici et pas dans admin-realm.json : `--import-realm` n'importe que les realms
# ABSENTS, un volume existant ne la recevrait jamais. Ajout seulement (rien n'est retiré), idempotent.
# Les `attributes` sont renvoyés EN ENTIER : on ne parie pas sur la profondeur du `--merge` de kcadm
# (sans quoi la PKCE `S256` du client pourrait partir avec).
ensure_ui_origin() { # <realm> <clientId> <origine>
  local id want got
  id="$(client_uuid "$1" "$2")"
  [ -n "$id" ] || die "client $2 absent du realm $1"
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
    || die "origine $3 non posée sur $1/$2 (ou PKCE perdue)"
  log "origine $3 autorisée sur $1/$2 (console de la pile compose)"
}

# Le thème de connexion « graal » (web/tools/keycloak-theme, monté par le compose). Posé ici parce que
# `--import-realm` n'importe que les realms ABSENTS : un `loginTheme` ajouté à admin-realm.json après
# le premier démarrage ne serait jamais lu. Idempotent.
ensure_login_theme() { # <realm> <theme>
  printf '{"loginTheme":"%s"}' "$2" | kcadm update "realms/$1" -f - --merge >/dev/null
  [ "$(kcadm get "realms/$1" --fields loginTheme | jq -r '.loginTheme')" = "$2" ] || die "loginTheme=$2 non appliqué sur $1"
  log "thème de connexion $2 posé sur le realm $1"
}

set_platform_admin_password() { # <password>
  local uid
  uid="$(kcadm get users -r "$REALM" -q username=platform-admin -q exact=true --fields id | jq -r '.[0].id // empty')"
  [ -n "$uid" ] || die "utilisateur platform-admin absent du realm $REALM"
  jq -nc --arg p "$1" '{type: "password", value: $p, temporary: false}' \
    | kcadm update "users/$uid/reset-password" -r "$REALM" -f - >/dev/null
}

# --- vérifications par de vrais jetons --------------------------------------------------------
verify() {
  local tok payload
  tok="$(client_credentials_token "$REALM" graal-seed "$1")"
  [ -n "$tok" ] || die "graal-seed : pas de jeton client_credentials"
  payload="$(jwt_payload "$tok")"
  jq -e --arg iss "$KC_URL/realms/$REALM" '.iss == $iss and .azp == "graal-seed" and (.realm_access.roles | index("platform-admin"))' \
    <<<"$payload" >/dev/null || die "graal-seed : jeton inattendu ($(jq -c '{iss, azp, roles: .realm_access.roles}' <<<"$payload"))"
  log "ok  graal-seed      → jeton client_credentials (iss=$KC_URL/realms/$REALM, rôle platform-admin)"

  tok="$(client_credentials_token "$REALM" graal-internal "$2")"
  [ -n "$tok" ] || die "graal-internal : pas de jeton client_credentials"
  log "ok  graal-internal  → jeton client_credentials"

  tok="$(client_credentials_token master graal-api-admin "$3")"
  [ -n "$tok" ] || die "graal-api-admin : pas de jeton client_credentials (realm master)"
  curl -sf --max-time 10 -H "Authorization: Bearer $tok" "$KC_URL/admin/realms/$REALM" >/dev/null \
    || die "graal-api-admin : l'API admin Keycloak refuse le jeton (rôle admin du realm master ?)"
  log "ok  graal-api-admin → jeton master + lecture de /admin/realms/$REALM"

  # admin-cli (client public par défaut de chaque realm) sert juste à valider le mot de passe.
  tok="$(printf '%s' "$4" | curl -sS --max-time 10 -X POST "$KC_URL/realms/$REALM/protocol/openid-connect/token" \
      --data-urlencode grant_type=password --data-urlencode client_id=admin-cli \
      --data-urlencode username=platform-admin --data-urlencode "password@-" | jq -r '.access_token // empty')"
  [ -n "$tok" ] || die "platform-admin : mot de passe refusé"
  log "ok  platform-admin  → mot de passe valide (password grant via admin-cli)"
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
  log "mot de passe admin/platform-admin → dev/.env (PLATFORM_ADMIN_PASSWORD)"
  [ "$DIRECT_GRANTS" -eq 0 ] || enable_direct_grants "$REALM" graal-ui
  ensure_login_theme "$REALM" graal
  ensure_ui_origin "$REALM" graal-ui "http://localhost:$(setting GRAAL_APP_PORT 8090)"

  # Identité de l'admin du realm master : c'est le chemin `keycloak.admin.*` (admin-cli + grant
  # password) que le backend legacy utilise pour provisionner les realms tenants. Valeurs issues de
  # la config compose, donc déjà validées par kc_login ci-dessus.
  env_set KEYCLOAK_ADMIN_USERNAME "$(cfg '.services.keycloak.environment.KC_BOOTSTRAP_ADMIN_USERNAME')"
  env_set KEYCLOAK_ADMIN_PASSWORD "$(cfg '.services.keycloak.environment.KC_BOOTSTRAP_ADMIN_PASSWORD')"

  # Valeurs non secrètes : dev/.env se suffit à lui-même pour lancer graal-api
  # (`set -a; . dev/.env; set +a`). Correspondance avec les propriétés : dev/keycloak/README.md.
  env_set KEYCLOAK_URL "$KC_URL"                       # keycloak.auth-endpoint
  env_set KEYCLOAK_URL_INTERNAL "$(kc_url_internal)"   # keycloak.auth-endpoint-internal (depuis k3d)
  env_set KEYCLOAK_ISSUERS "$KC_URL"                   # keycloak.issuers (KC_HOSTNAME fige l'iss)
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
  printf '%s\n' "${C_GREEN}bootstrap Keycloak OK${C_OFF} — secrets dans dev/.env (jamais dans git)."
}

main
