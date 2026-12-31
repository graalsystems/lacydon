#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# keycloak smoke — the derived image no longer carries a vulnerable ca-certificates or an eMudhra root (JRE
# cacerts, PEM bundles, OpenSSL hashed directory), keeps the upstream identity, and starts THE WAY THE CHART
# STARTS IT: throwaway PostgreSQL, `kc.sh start` with the arguments and variables of deploy/keycloak
# (jdbc-ping cache, health and metrics), `admin` realm rendered by `helm template` and imported, `graal` theme
# mounted; DEFAULT identity (no --user), no capability, no escalation. The chart does not set
# readOnlyRootFilesystem (and `kc.sh start` without --optimized writes under /opt/keycloak at startup): the
# rootfs stays writable, as in the pod.
#
# Usage: runtime-images/keycloak/smoke.sh <image> [<tool image>]
#   Tool image (rpm and curl, absent from the Keycloak image): by default upstream apache/polaris:1.8.0 at the
#   index digest pinned in runtime-images/polaris/Dockerfile — the one the Dockerfile uses as a local build stage.
# Requires helm (realm rendering) and Docker. No secret: all passwords are drawn at random and thrown away.
set -euo pipefail
IMAGE=${1:?image}
TOOL_IMAGE_REF=${2:-apache/polaris@sha256:347615e736cab2c9be0d8c464552ac930be4755302bb0aeb745216bbae99ba5b}
EXPECTED_CA=2026.2.92_v9.0.319-90.3.el9_8
PATTERN='emsign|emudhra|aaa certificate services'
ROOT_DIR="$(cd "$(dirname "$0")/../.." && pwd)"
ID="smoke-keycloak-$$"
NET="$ID"; PG="$ID-pg"; SRV="$ID-srv"
TMP="$(mktemp -d)"
clean_up() { docker rm -f "$SRV" "$PG" >/dev/null 2>&1 || true; docker network rm "$NET" >/dev/null 2>&1 || true; rm -rf "$TMP"; }
trap clean_up EXIT
randhex() { head -c 18 /dev/urandom | od -An -tx1 | tr -d ' \n'; }

echo "• default identity"
[ "$(docker run --rm --entrypoint id "$IMAGE" -u)" = 1000 ] || { echo "✘ default uid ≠ 1000"; exit 1; }
[ "$(docker run --rm --entrypoint id "$IMAGE" -g)" = 0 ] || { echo "✘ default gid ≠ 0"; exit 1; }
ep=$(docker image inspect "$IMAGE" --format '{{json .Config.Entrypoint}}')
[ "$ep" = '["/opt/keycloak/bin/kc.sh"]' ] || { echo "✘ entrypoint $ep"; exit 1; }
echo "  uid:gid 1000:0, entrypoint $ep"

echo "• package (image rpm database, read by the tool: the image has no rpm)"
c=$(docker create "$IMAGE")
docker cp -q "$c:/var/lib/rpm" "$TMP/rpm"; docker rm "$c" >/dev/null
chmod -R a+rX "$TMP/rpm"
ca=$(docker run --rm -v "$TMP/rpm:/rpmdb:ro" --entrypoint rpm "$TOOL_IMAGE_REF" --dbpath /rpmdb -q --qf '%{VERSION}-%{RELEASE}' ca-certificates)
[ "$ca" = "$EXPECTED_CA" ] || { echo "✘ ca-certificates $ca, expected $EXPECTED_CA"; exit 1; }
echo "  ca-certificates $ca"

echo "• roots eMudhra / emSign"
docker run --rm --entrypoint bash -e PATTERN="$PATTERN" "$IMAGE" -c '
  set -eu
  E=/etc/pki/ca-trust/extracted
  j=$(keytool -list -v -cacerts -storepass changeit 2>/dev/null | grep -ciE "emudhra|emsign|AAA Certificate Services" || true)
  n=$(keytool -list -cacerts -storepass changeit 2>/dev/null | grep -c trustedCertEntry)
  p=$(cat $E/pem/{tls,email,objsign}-ca-bundle.pem | grep -ciE "^# .*(${PATTERN})" || true)
  h=$(ls $E/pem/directory-hash | grep -ciE "emsign|emudhra|aaa_certificate_services" || true)
  b=$(ls /etc/pki/ca-trust/source/blocklist | grep -c "^graal-emudhra-.*\.der$" || true)
  c=$(readlink -f /usr/lib/jvm/jre/lib/security/cacerts 2>/dev/null || readlink -f "$(dirname "$(readlink -f "$(command -v java)")")/../lib/security/cacerts")
  echo "  JRE cacerts: $j (out of $n entries, $c); PEM bundles: $p; hashed directory: $h; in blocklist: $b"
  [ "$j" = 0 ] && [ "$p" = 0 ] && [ "$h" = 0 ] && [ "$b" -gt 0 ] && [ "$c" = $E/java/cacerts ]
' || { echo "✘ eMudhra root left (or empty blocklist, or JRE store moved)"; exit 1; }

echo "• admin realm rendered by the chart"
command -v helm >/dev/null || { echo "✘ helm required"; exit 1; }
helm template graal-keycloak "$ROOT_DIR/deploy/keycloak" --namespace graal \
  --set-string keycloakx.image.repository=smoke.invalid/graal-runtime/keycloak \
  --set-string urls.console=https://console.smoke.invalid --set-string urls.identity=https://identity.smoke.invalid \
  --set-string global.graal.identityUrl=https://identity.smoke.invalid --show-only templates/realm-configmap.yaml \
  | python3 -c '
import sys, yaml
d = yaml.safe_load(sys.stdin)
open(sys.argv[1], "w").write(d["data"]["realm-export.admin.json"])' "$TMP/realm-export.admin.json"
mkdir -p "$TMP/import"; mv "$TMP/realm-export.admin.json" "$TMP/import/"; chmod -R a+rX "$TMP/import"
python3 -c 'import json,sys; r=json.load(open(sys.argv[1])); print("  realm", r["realm"], "—", len(r.get("clients",[])), "clients")' "$TMP/import/realm-export.admin.json"

echo "• startup, chart shape"
docker network create "$NET" >/dev/null
MDP_PG="$(randhex)"
docker run -d --name "$PG" --network "$NET" -e POSTGRES_USER=keycloak -e POSTGRES_DB=keycloak \
  -e POSTGRES_PASSWORD="$MDP_PG" postgres:17-alpine >/dev/null
for _ in $(seq 1 30); do docker exec "$PG" pg_isready -U keycloak -d keycloak >/dev/null 2>&1 && break; sleep 1; done
sleep 2
# Variables: those of the rendered StatefulSet (keycloakx subchart + extraEnv of deploy/keycloak), throwaway
# values; the chart's `--hostname=$(KC_HOSTNAME)` is expanded by the kubelet: here we pass the value itself.
docker run -d --name "$SRV" --network "$NET" --cap-drop=ALL --security-opt=no-new-privileges \
  -e KC_HTTP_RELATIVE_PATH=/ -e KC_CACHE=ispn -e KC_CACHE_STACK=jdbc-ping -e KC_PROXY_HEADERS=xforwarded \
  -e KC_HTTP_ENABLED=true -e KC_METRICS_ENABLED=true -e KC_HEALTH_ENABLED=true \
  -e KC_HOSTNAME=https://identity.smoke.invalid -e KC_DB=postgres \
  -e "KC_DB_URL=jdbc:postgresql://$PG:5432/keycloak" -e KC_DB_USERNAME=keycloak -e "KC_DB_PASSWORD=$MDP_PG" \
  -e KC_BOOTSTRAP_ADMIN_USERNAME=smoke-admin -e "KC_BOOTSTRAP_ADMIN_PASSWORD=$(randhex)" \
  -e "PLATFORM_ADMIN_PASSWORD=$(randhex)" -e "GRAAL_SEED_CLIENT_SECRET=$(randhex)" \
  -e "GRAAL_INTERNAL_CLIENT_SECRET=$(randhex)" -e "KEYCLOAK_FEDERATED_CLIENT_SECRET=$(randhex)" \
  -v "$TMP/import:/opt/keycloak/data/import:ro" \
  -v "$ROOT_DIR/web/tools/keycloak-theme/graal/login:/opt/keycloak/themes/graal/login:ro" \
  "$IMAGE" start --hostname=https://identity.smoke.invalid --proxy-headers=xforwarded --http-enabled=true --import-realm >/dev/null
# Public requests arrive as through the ingress, which terminates TLS: `Host` and `X-Forwarded-*` of the public
# host (KC_HOSTNAME). Without them, the `admin` realm (`sslRequired: all`) answers 403 "HTTPS required".
INGRESS=(-H 'Host: identity.smoke.invalid' -H 'X-Forwarded-Host: identity.smoke.invalid' -H 'X-Forwarded-Proto: https' -H 'X-Forwarded-Port: 443')
probe() { docker run --rm --network "$NET" --entrypoint curl "$TOOL_IMAGE_REF" -s -o /dev/null -w '%{http_code}' "$@" || true; }
ok=""
for _ in $(seq 1 90); do
  [ "$(probe "http://$SRV:9000/health/ready")" = 200 ] && { ok=1; break; }
  docker inspect -f '{{.State.Running}}' "$SRV" 2>/dev/null | grep -q true || break
  sleep 2
done
[ -n "$ok" ] || { docker logs "$SRV" 2>&1 | tail -40; echo "✘ /health/ready (management port 9000) never 200"; exit 1; }
for file_or_url_path in health health/started health/ready health/live; do
  c=$(probe "http://$SRV:9000/$file_or_url_path"); echo "  :9000/$file_or_url_path : $c"; [ "$c" = 200 ] || exit 1
done
c=$(probe "${INGRESS[@]}" "http://$SRV:8080/realms/admin/.well-known/openid-configuration"); echo "  OIDC discovery of the admin realm: $c"
[ "$c" = 200 ] || { docker logs "$SRV" 2>&1 | tail -40; echo "✘ admin realm not imported"; exit 1; }
LOGIN="http://$SRV:8080/realms/admin/protocol/openid-connect/auth?client_id=graal-ui&response_type=code&scope=openid"
LOGIN="$LOGIN&redirect_uri=https%3A%2F%2Fconsole.smoke.invalid%2Fcallback&code_challenge=$(randhex)$(randhex)&code_challenge_method=S256"
c=$(probe "${INGRESS[@]}" "$LOGIN"); echo "  login page (graal-ui, PKCE): $c"
[ "$c" = 200 ] || { docker logs "$SRV" 2>&1 | tail -40; echo "✘ login page"; exit 1; }
docker run --rm --network "$NET" --entrypoint curl "$TOOL_IMAGE_REF" -s "${INGRESS[@]}" "$LOGIN" | grep -q 'graal.css' \
  || { echo "✘ the login page does not serve the graal theme"; exit 1; }
echo "  graal theme served (graal.css)"
[ "$(docker exec "$SRV" id -u)" = 1000 ] || { echo "✘ the server does not run as 1000"; exit 1; }
v=$(docker logs "$SRV" 2>&1 | grep -aoE 'Keycloak [0-9][0-9.]+' | head -1 || true)
echo "  server: ${v:-version not read}, uid 1000, no capability"
echo "SMOKE keycloak OK"
