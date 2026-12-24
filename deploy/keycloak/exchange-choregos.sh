#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Authorizes the RFC 8693 token exchange "Choregos -> graal" in ONE tenant realm ("Talk to your data" journey,
# docs/strategy/talk-to-your-data-journey.md). Idempotent, deletes nothing. See deploy/keycloak/README-exchange.md (header below).
#
# Why a script and not realm-export.admin.json: the person's token comes from the `platform` realm of Choregos's SHARED
# Keycloak (another Keycloak); the MCP gate requires `iss` = TENANT realm; tenant realms are
# created by graal-api, not by the export. It is therefore an EXTERNAL -> INTERNAL exchange (Keycloak "V1",
# preview/deprecated: `--features=token-exchange:v1,admin-fine-grained-authz:v1`, chart:
# keycloakx.features.tokenExchangeV1). The standard V2 exchange cannot take a token from another issuer.
#
# What the script sets in realm $REALM:
#   - `choregos` OIDC IdP (Choregos platform realm), linkOnly + hideOnLogin: NO account created, NO login through it;
#     the user must already exist in the realm AND be linked (federated identity) to their Choregos account;
#   - `graal-api` client (bearer-only): it only serves to carry the `aud` audience of the exchanged token;
#   - confidential client `$EXCHANGE_CLIENT_ID` (without any flow): the exchange identity declared on the Choregos side;
#   - fine-grained `token-exchange` permission on the IdP AND on `graal-api`, granted to the exchange client ONLY
#     (`choregos-exchange` policy).
#
# Inputs (environment; NO value in git):
#   KC_URL                 Keycloak base (https://identity.dev.graal.systems)
#   KC_ADMIN_TOKEN         admin token of the master realm (or KC_ADMIN_USER / KC_ADMIN_PASSWORD)
#   REALM                  tenant realm
#   CHOREGOS_ISSUER        iss of Choregos tokens (e.g. https://sso.example.com/realms/platform)
#   CHOREGOS_BACKCHANNEL   optional: service base for jwks/userinfo/token if the public URL is not reachable from Keycloak
#   EXCHANGE_CLIENT_ID     default choregos-exchange; EXCHANGE_CLIENT_SECRET is the Infisical key (the same secret on the
#                          Choregos side: CHOREGOS_TOKEN_EXCHANGE_CLIENT_SECRET)
#   IDP_CLIENT_ID          default choregos (Choregos's client in its realm; used by the IdP only)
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
say() { echo "exchange-choregos[$REALM] : $*"; }
cid() { api GET "/$REALM/clients?clientId=$1" | jq -r '.[0].id // empty'; }

# 1. IdP
IDP=$(jq -nc --arg a $ALIAS --arg f "$FRONT" --arg b "$BACK" --arg c "$IDP_CLIENT_ID" '{alias:$a,providerId:"oidc",displayName:"Choregos",
  enabled:true,linkOnly:true,hideOnLogin:true,trustEmail:false,storeToken:false,addReadTokenRoleOnCreate:false,authenticateByDefault:false,
  config:{issuer:$f,authorizationUrl:($f+"/protocol/openid-connect/auth"),tokenUrl:($b+"/protocol/openid-connect/token"),
  jwksUrl:($b+"/protocol/openid-connect/certs"),userInfoUrl:($b+"/protocol/openid-connect/userinfo"),useJwksUrl:"true",
  validateSignature:"true",clientId:$c,clientAuthMethod:"client_secret_post",syncMode:"IMPORT"}}')
if api GET "/$REALM/identity-provider/instances/$ALIAS" >/dev/null 2>&1; then
  api PUT "/$REALM/identity-provider/instances/$ALIAS" -d "$IDP" >/dev/null; say "IdP $ALIAS reconciled"
else api POST "/$REALM/identity-provider/instances" -d "$IDP" >/dev/null; say "IdP $ALIAS created"; fi

# 2. Clients
[ -n "$(cid $AUD)" ] || { api POST "/$REALM/clients" -d "{\"clientId\":\"$AUD\",\"bearerOnly\":true}" >/dev/null; say "client $AUD created"; }
if [ -z "$(cid "$EXCHANGE_CLIENT_ID")" ]; then
  jq -nc --arg c "$EXCHANGE_CLIENT_ID" --arg s "$EXCHANGE_CLIENT_SECRET" '{clientId:$c,secret:$s,publicClient:false,clientAuthenticatorType:"client-secret",
    standardFlowEnabled:false,implicitFlowEnabled:false,directAccessGrantsEnabled:false,serviceAccountsEnabled:false}' \
    | api POST "/$REALM/clients" -d @- >/dev/null; say "client $EXCHANGE_CLIENT_ID created"
fi

# 3. Fine-grained permissions: a single client has the right. Enable the permissions BEFORE: this is what initializes
#    the authorization of the realm-management client (without which the policy cannot be created).
RM=$(cid realm-management); EX=$(cid "$EXCHANGE_CLIENT_ID"); AUDID=$(cid $AUD)
AZ="/$REALM/clients/$RM/authz/resource-server"
P_IDP=$(api PUT "/$REALM/identity-provider/instances/$ALIAS/management/permissions" -d '{"enabled":true}' | jq -r '.scopePermissions["token-exchange"]')
P_AUD=$(api PUT "/$REALM/clients/$AUDID/management/permissions" -d '{"enabled":true}' | jq -r '.scopePermissions["token-exchange"]')
polid() { api GET "$AZ/policy?name=$POLICY" | jq -r '.[] | select(.name=="'$POLICY'") | .id'; }
POL=$(polid)
if [ -z "$POL" ]; then
  api POST "$AZ/policy/client" -d "{\"name\":\"$POLICY\",\"logic\":\"POSITIVE\",\"decisionStrategy\":\"UNANIMOUS\",\"clients\":[\"$EX\"]}" >/dev/null
  POL=$(polid); say "policy $POLICY created"
fi
for perm in "$P_IDP" "$P_AUD"; do
  api GET "$AZ/permission/scope/$perm" | jq -c --arg p "$POL" '.policies=[$p]' | api PUT "$AZ/permission/scope/$perm" -d @- >/dev/null
done
say "token-exchange permissions (IdP + $AUD) -> $EXCHANGE_CLIENT_ID only"
