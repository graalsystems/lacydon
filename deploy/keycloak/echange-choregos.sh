#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Autorise l'échange de jeton RFC 8693 « Choregos -> graal » dans UN realm de locataire (parcours « Talk to your data »,
# docs/strategie/parcours-talk-to-your-data.md). Idempotent, ne supprime rien. Voir deploy/keycloak/README-echange.md (en-tête ci-dessous).
#
# Pourquoi un script et pas realm-export.admin.json : le jeton de la personne vient du realm `platform` du Keycloak
# PARTAGÉ de Choregos (un autre Keycloak) ; la porte MCP exige `iss` = realm du LOCATAIRE ; les realms de locataires sont
# créés par graal-api, pas par l'export. C'est donc un échange EXTERNE -> INTERNE (Keycloak « V1 », preview/déprécié :
# `--features=token-exchange:v1,admin-fine-grained-authz:v1`, chart : keycloakx.features.tokenExchangeV1). L'échange
# standard V2 ne sait pas prendre un jeton d'un autre émetteur.
#
# Ce que le script pose dans le realm $REALM :
#   - IdP OIDC `choregos` (royaume platform de Choregos), linkOnly + hideOnLogin : AUCUN compte créé, AUCUNE connexion par là ;
#     l'utilisateur doit déjà exister dans le realm ET être lié (identité fédérée) à son compte Choregos ;
#   - client `graal-api` (bearer-only) : il ne sert qu'à porter l'audience `aud` du jeton échangé ;
#   - client confidentiel `$EXCHANGE_CLIENT_ID` (sans aucun flux) : l'identité d'échange déclarée côté Choregos ;
#   - permission fine `token-exchange` sur l'IdP ET sur `graal-api`, accordée au SEUL client d'échange (politique `choregos-exchange`).
#
# Entrées (environnement ; AUCUNE valeur dans git) :
#   KC_URL                 base de Keycloak (https://identity.dev.graal.systems)
#   KC_ADMIN_TOKEN         jeton admin du realm master (ou KC_ADMIN_USER / KC_ADMIN_PASSWORD)
#   REALM                  realm du locataire
#   CHOREGOS_ISSUER        iss des jetons de Choregos (ex. https://sso.example.com/realms/platform)
#   CHOREGOS_BACKCHANNEL   facultatif : base de service pour jwks/userinfo/token si l'URL publique n'est pas joignable depuis Keycloak
#   EXCHANGE_CLIENT_ID     défaut choregos-exchange ; EXCHANGE_CLIENT_SECRET : clé Infisical (le même secret côté Choregos :
#                          CHOREGOS_TOKEN_EXCHANGE_CLIENT_SECRET)
#   IDP_CLIENT_ID          défaut choregos (client de Choregos dans son realm ; sert à l'IdP seulement)
set -euo pipefail
: "${KC_URL:?}" "${REALM:?}" "${CHOREGOS_ISSUER:?}" "${EXCHANGE_CLIENT_SECRET:?}"
EXCHANGE_CLIENT_ID=${EXCHANGE_CLIENT_ID:-choregos-exchange}; IDP_CLIENT_ID=${IDP_CLIENT_ID:-choregos}
AUD=graal-api; ALIAS=choregos; POLICY=choregos-exchange
FRONT=${CHOREGOS_ISSUER%/}; BACK=${CHOREGOS_BACKCHANNEL:-$FRONT}; BACK=${BACK%/}
tok() {
  [ -n "${KC_ADMIN_TOKEN:-}" ] && { echo "$KC_ADMIN_TOKEN"; return; }
  curl -sf "$KC_URL/realms/master/protocol/openid-connect/token" -d grant_type=password -d client_id=admin-cli \
    -d username="$KC_ADMIN_USER" --data-urlencode password="$KC_ADMIN_PASSWORD" | jq -r .access_token
}
api() { local m=$1 p=$2; shift 2; curl -sf -X "$m" "$KC_URL/admin/realms$p" -H "Authorization: Bearer $(tok)" -H 'Content-Type: application/json' "$@"; }
say() { echo "echange-choregos[$REALM] : $*"; }
cid() { api GET "/$REALM/clients?clientId=$1" | jq -r '.[0].id // empty'; }

# 1. IdP
IDP=$(jq -nc --arg a $ALIAS --arg f "$FRONT" --arg b "$BACK" --arg c "$IDP_CLIENT_ID" '{alias:$a,providerId:"oidc",displayName:"Choregos",
  enabled:true,linkOnly:true,hideOnLogin:true,trustEmail:false,storeToken:false,addReadTokenRoleOnCreate:false,authenticateByDefault:false,
  config:{issuer:$f,authorizationUrl:($f+"/protocol/openid-connect/auth"),tokenUrl:($b+"/protocol/openid-connect/token"),
  jwksUrl:($b+"/protocol/openid-connect/certs"),userInfoUrl:($b+"/protocol/openid-connect/userinfo"),useJwksUrl:"true",
  validateSignature:"true",clientId:$c,clientAuthMethod:"client_secret_post",syncMode:"IMPORT"}}')
if api GET "/$REALM/identity-provider/instances/$ALIAS" >/dev/null 2>&1; then
  api PUT "/$REALM/identity-provider/instances/$ALIAS" -d "$IDP" >/dev/null; say "IdP $ALIAS rapproché"
else api POST "/$REALM/identity-provider/instances" -d "$IDP" >/dev/null; say "IdP $ALIAS créé"; fi

# 2. Clients
[ -n "$(cid $AUD)" ] || { api POST "/$REALM/clients" -d "{\"clientId\":\"$AUD\",\"bearerOnly\":true}" >/dev/null; say "client $AUD créé"; }
if [ -z "$(cid "$EXCHANGE_CLIENT_ID")" ]; then
  jq -nc --arg c "$EXCHANGE_CLIENT_ID" --arg s "$EXCHANGE_CLIENT_SECRET" '{clientId:$c,secret:$s,publicClient:false,clientAuthenticatorType:"client-secret",
    standardFlowEnabled:false,implicitFlowEnabled:false,directAccessGrantsEnabled:false,serviceAccountsEnabled:false}' \
    | api POST "/$REALM/clients" -d @- >/dev/null; say "client $EXCHANGE_CLIENT_ID créé"
fi

# 3. Permissions fines : un seul client a le droit. Activer les permissions AVANT : c'est ce qui initialise l'autorisation
#    du client realm-management (sans quoi la politique ne peut pas être créée).
RM=$(cid realm-management); EX=$(cid "$EXCHANGE_CLIENT_ID"); AUDID=$(cid $AUD)
AZ="/$REALM/clients/$RM/authz/resource-server"
P_IDP=$(api PUT "/$REALM/identity-provider/instances/$ALIAS/management/permissions" -d '{"enabled":true}' | jq -r '.scopePermissions["token-exchange"]')
P_AUD=$(api PUT "/$REALM/clients/$AUDID/management/permissions" -d '{"enabled":true}' | jq -r '.scopePermissions["token-exchange"]')
polid() { api GET "$AZ/policy?name=$POLICY" | jq -r '.[] | select(.name=="'$POLICY'") | .id'; }
POL=$(polid)
if [ -z "$POL" ]; then
  api POST "$AZ/policy/client" -d "{\"name\":\"$POLICY\",\"logic\":\"POSITIVE\",\"decisionStrategy\":\"UNANIMOUS\",\"clients\":[\"$EX\"]}" >/dev/null
  POL=$(polid); say "politique $POLICY créée"
fi
for perm in "$P_IDP" "$P_AUD"; do
  api GET "$AZ/permission/scope/$perm" | jq -c --arg p "$POL" '.policies=[$p]' | api PUT "$AZ/permission/scope/$perm" -d @- >/dev/null
done
say "permissions token-exchange (IdP + $AUD) -> $EXCHANGE_CLIENT_ID seul"
