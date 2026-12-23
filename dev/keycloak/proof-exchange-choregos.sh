#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Proof of the Choregos -> graal token exchange against a LOCAL Keycloak (same version as the chart, 26.7.5).
# Realm `platform` = that of Choregos (sso.shared); realm `tenant1` = a graal tenant. Everything is disposable.
# Sets up the configuration with deploy/keycloak/exchange-choregos.sh (the real script), then runs:
#   the person's token -> (1) refusal: unlinked person -> link -> (2) `tenant1` token, aud=graal-api; (3) intruder refused;
#   (4) replay of the script (idempotence). Usage: dev/keycloak/proof-exchange-choregos.sh [image]; Docker, curl, jq.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
S1=$(openssl rand -hex 12); S2=$(openssl rand -hex 12)  # throwaway secrets of the local Keycloak
IMG=${1:-quay.io/keycloak/keycloak:26.7.5}; PORT=${PORT:-28432}; N=kcx-proof; KC=http://localhost:$PORT
docker rm -f $N >/dev/null 2>&1 || true
trap 'docker rm -f $N >/dev/null 2>&1 || true' EXIT
# -p PORT:PORT + --http-port: the Keycloak URL is the same seen from the host and from inside (the IdP calls
# `platform` back).
docker run -d --name $N -p $PORT:$PORT -e KC_BOOTSTRAP_ADMIN_USERNAME=admin -e KC_BOOTSTRAP_ADMIN_PASSWORD=admin \
  "$IMG" start-dev --http-port=$PORT --features=token-exchange:v1,admin-fine-grained-authz:v1 >/dev/null
until curl -sf $KC/realms/master >/dev/null; do sleep 2; done
tok() { curl -sf $KC/realms/master/protocol/openid-connect/token -d grant_type=password -d client_id=admin-cli -d username=admin -d password=admin | jq -r .access_token; }
api() { local m=$1 p=$2; shift 2; curl -sf -X "$m" "$KC/admin/realms$p" -H "Authorization: Bearer $(tok)" -H 'Content-Type: application/json' "$@"; }
jwt() { cut -d. -f2 <<<"$1" | tr '_-' '/+' | base64 -d 2>/dev/null | jq -c "$2"; }
exch() { curl -s $KC/realms/tenant1/protocol/openid-connect/token -d grant_type=urn:ietf:params:oauth:grant-type:token-exchange \
  -d client_id="$1" -d client_secret="$2" -d subject_token="$SUBJ" -d subject_issuer=choregos -d subject_token_type=urn:ietf:params:oauth:token-type:access_token \
  -d requested_token_type=urn:ietf:params:oauth:token-type:access_token -d audience=graal-api; }

# Choregos realm: the person
api POST "" -d '{"realm":"platform","enabled":true,"sslRequired":"none"}'
api POST /platform/clients -d '{"clientId":"choregos","publicClient":true,"directAccessGrantsEnabled":true}'
api POST /platform/users -d '{"username":"alice","email":"alice@example.org","emailVerified":true,"firstName":"Alice","lastName":"A","enabled":true,"credentials":[{"type":"password","value":"alice","temporary":false}]}'
# tenant realm (graal-api creates the users there): alice already exists, NOT linked
api POST "" -d '{"realm":"tenant1","enabled":true,"sslRequired":"none"}'
api POST /tenant1/users -d '{"username":"alice","email":"alice@example.org","emailVerified":true,"firstName":"Alice","lastName":"A","enabled":true}'

export KC_URL=$KC KC_ADMIN_USER=admin KC_ADMIN_PASSWORD=admin REALM=tenant1 CHOREGOS_ISSUER=$KC/realms/platform EXCHANGE_CLIENT_SECRET=$S1
echo "== configuration"; "$HERE/../../deploy/keycloak/exchange-choregos.sh"

SUBJ=$(curl -sf $KC/realms/platform/protocol/openid-connect/token -d grant_type=password -d client_id=choregos -d scope=openid -d username=alice -d password=alice | jq -r .access_token)
echo "== the person's token:"; jwt "$SUBJ" '{iss,azp,email}'
echo "== 1. person NOT linked:"; R=$(exch choregos-exchange $S1); jq -c . <<<"$R"
[ "$(jq -r .access_token <<<"$R")" = null ] || { echo "FAILURE: an unlinked account was able to exchange" >&2; exit 1; }
SUB=$(jwt "$SUBJ" .sub | tr -d '"'); UID_T=$(api GET "/tenant1/users?username=alice&exact=true" | jq -r '.[0].id')
api POST /tenant1/users/$UID_T/federated-identity/choregos -d "{\"identityProvider\":\"choregos\",\"userId\":\"$SUB\",\"userName\":\"alice\"}"
echo "== 2. after linking:"; R=$(exch choregos-exchange $S1); OUT=$(jq -r .access_token <<<"$R"); [ "$OUT" != null ] || { echo "$R"; echo "exchange FAILED" >&2; exit 1; }
jwt "$OUT" '{iss,azp,aud,email,sub}'
[ "$(jwt "$OUT" .iss)" = "\"$KC/realms/tenant1\"" ] && jwt "$OUT" .aud | grep -q graal-api && echo "OK : iss = realm of the tenant, aud contains graal-api"
[ "$(api GET "/tenant1/users?username=alice&exact=true" | jq length)" = 1 ] && echo "OK: no account created"
echo "== 3. another client of the realm:"
api POST /tenant1/clients -d "{\"clientId\":\"intrus\",\"publicClient\":false,\"secret\":\"$S2\"}"
exch intrus $S2 | jq -c .
echo "== 4. script replay (idempotence):"; "$HERE/../../deploy/keycloak/exchange-choregos.sh"
R=$(exch choregos-exchange $S1); [ "$(jq -r .access_token <<<"$R")" != null ] && echo "OK: the exchange still works after replay"
