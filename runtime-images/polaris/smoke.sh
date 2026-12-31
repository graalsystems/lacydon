#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# polaris smoke — the derived image no longer carries a vulnerable ca-certificates or an eMudhra root (system
# store, PEM bundles, JRE cacerts), keeps the upstream identity, and starts THE WAY THE CHART STARTS IT:
# PostgreSQL, realm bootstrap by the administration tool (two passes: idempotence), then the server
# with external authentication, non-root, read-only rootfs, no capability; Quarkus health on the
# management port (8182) and catalog API on 8181 (401 without a token).
#
# Usage: runtime-images/polaris/smoke.sh <image> [<administration tool image>]
#   Default tool: upstream apache/polaris-admin-tool:1.8.0 at the index digest of
#   runtime-images/polaris-admin-tool/Dockerfile (the chart pulls its copy graal/polaris-admin-tool:1.8.0).
# No secret: the database password is drawn at random on each pass and thrown away.
set -euo pipefail
IMAGE=${1:?image}
ADMIN=${2:-apache/polaris-admin-tool@sha256:34dde19bb321aef5925a14ba90b69e26e982a5dcbda76a9d0cfc1aac1534ba4e}
EXPECTED_CA=2026.2.92_v9.0.319-90.3.el9_8
PATTERN='emsign|emudhra|aaa certificate services'
ID="smoke-polaris-$$"
NET="$ID"
PG="$ID-pg"; SRV="$ID-srv"
clean_up() { docker rm -f "$SRV" "$PG" >/dev/null 2>&1 || true; docker network rm "$NET" >/dev/null 2>&1 || true; }
trap clean_up EXIT

echo "• default identity and package"
[ "$(docker run --rm --entrypoint id "$IMAGE" -u)" = 10000 ] || { echo "✘ default uid ≠ 10000"; exit 1; }
[ "$(docker run --rm --entrypoint id "$IMAGE" -g)" = 10001 ] || { echo "✘ default gid ≠ 10001"; exit 1; }
ca=$(docker run --rm --entrypoint rpm "$IMAGE" -q --qf '%{VERSION}-%{RELEASE}' ca-certificates)
[ "$ca" = "$EXPECTED_CA" ] || { echo "✘ ca-certificates $ca, expected $EXPECTED_CA"; exit 1; }
echo "  uid:gid 10000:10001, ca-certificates $ca"

echo "• replaced libraries (upstream file name, content of the fixed version: Dockerfile, point 4)"
docker run --rm -i --workdir /deployments/lib/main --entrypoint sha256sum "$IMAGE" -c - <<'SUMS' || { echo "✘ library not replaced"; exit 1; }
bdef5f8841145cd76c4c605ff301bc840eea0d5292332b7b892a93316c0d8ee1  org.apache.httpcomponents.client5.httpclient5-5.6.3.jar
109b6c65c134fd65a424563c8377510f4d42e278e9fef0961d0450173e65496a  org.apache.kafka.kafka-clients-4.2.1.jar
cd0ac4425d2c8449723c93d66ec4379faf1093eb6609ede83e49947f90a772e8  com.aayushatharva.brotli4j.brotli4j-1.23.0.jar
2fee8a977d617c4904f3260eca8a294927ec5364026478f82014484e96e8bfa5  com.aayushatharva.brotli4j.service-1.23.0.jar
SUMS

echo "• roots eMudhra / emSign"
docker run --rm --entrypoint bash -e PATTERN="$PATTERN" "$IMAGE" -c '
  set -eu
  a=$(trust list --filter=ca-anchors | grep -ciE "label: .*(${PATTERN})" || true)
  p=$(cat /etc/pki/ca-trust/extracted/pem/{tls,email,objsign}-ca-bundle.pem | grep -ciE "^# .*(${PATTERN})" || true)
  j=$(keytool -list -v -cacerts -storepass changeit 2>/dev/null | grep -ciE "emudhra|emsign|AAA Certificate Services" || true)
  n=$(keytool -list -cacerts -storepass changeit 2>/dev/null | grep -c trustedCertEntry)
  b=$(trust list --filter=blocklist | grep -ciE "label: .*(${PATTERN})" || true)
  echo "  system anchors: $a; PEM bundles: $p; JRE cacerts: $j (out of $n entries); in blocklist: $b"
  [ "$a" = 0 ] && [ "$p" = 0 ] && [ "$j" = 0 ] && [ "$b" -gt 0 ]
' || { echo "✘ eMudhra root left (or empty blocklist)"; exit 1; }

echo "• startup, chart shape"
docker network create "$NET" >/dev/null
MDP="$(head -c 16 /dev/urandom | od -An -tx1 | tr -d ' \n')"
docker run -d --name "$PG" --network "$NET" -e POSTGRES_USER=polaris -e POSTGRES_DB=polaris \
  -e POSTGRES_PASSWORD="$MDP" postgres:17-alpine >/dev/null
for _ in $(seq 1 30); do docker exec "$PG" pg_isready -U polaris -d polaris >/dev/null 2>&1 && break; sleep 1; done
sleep 2
ENV=(-e POLARIS_PERSISTENCE_TYPE=relational-jdbc
     -e "QUARKUS_DATASOURCE_JDBC_URL=jdbc:postgresql://$PG:5432/polaris?sslmode=disable&currentSchema=public"
     -e QUARKUS_DATASOURCE_USERNAME=polaris -e "QUARKUS_DATASOURCE_PASSWORD=$MDP" -e JAVA_MAX_MEM_RATIO=60)
HARDENED=(--read-only --tmpfs /tmp --cap-drop=ALL --security-opt=no-new-privileges)
# The bootstrap, as the chart’s `bootstrap` initContainer runs it (root secret drawn into a file, thrown away).
BOOTSTRAP='set -eu; umask 077; f=/tmp/root.yaml; s="$(head -c 16 /dev/urandom | od -An -tx1 | tr -d " \n")";
printf "POLARIS:\n  client-id: root\n  client-secret: \"%s\"\n" "$s" > "$f"; unset s; rc=0;
/opt/jboss/container/java/run/run-java.sh bootstrap -f "$f" || rc=$?; rm -f "$f"; exit "$rc"'
for pass_name in 1 2; do
  output=$(docker run --rm --network "$NET" --user 10000:10001 "${HARDENED[@]}" "${ENV[@]}" \
    --entrypoint /usr/bin/bash "$ADMIN" -c "$BOOTSTRAP" 2>&1) || { echo "$output" | tail -20; echo "✘ bootstrap $pass_name"; exit 1; }
  echo "  bootstrap $pass_name: $(echo "$output" | grep -aiE 'bootstrap|realm' | tail -1 | cut -c1-160)"
done
# The server: the image WITHOUT --user (default identity), chart environment. The OIDC issuer is
# unreachable here: health and the refusal without a token do not depend on it.
docker run -d --name "$SRV" --network "$NET" "${HARDENED[@]}" "${ENV[@]}" \
  -e QUARKUS_HTTP_PORT=8181 -e QUARKUS_MANAGEMENT_PORT=8182 -e POLARIS_REALM_CONTEXT_REALMS=POLARIS \
  -e QUARKUS_LOG_FILE_ENABLED=false -e AWS_REGION=us-east-1 \
  -e POLARIS_AUTHENTICATION_TYPE=external -e QUARKUS_OIDC_TENANT_ENABLED=true \
  -e QUARKUS_OIDC_AUTH_SERVER_URL=http://emetteur.invalid/realms/graal -e QUARKUS_OIDC_CLIENT_ID=polaris \
  -e QUARKUS_OIDC_APPLICATION_TYPE=service -e QUARKUS_OIDC_TOKEN_AUDIENCE=polaris \
  -e QUARKUS_OIDC_ROLES_ROLE_CLAIM_PATH=roles -e POLARIS_OIDC_PRINCIPAL_MAPPER_NAME_CLAIM_PATH=sub \
  "$IMAGE" >/dev/null
# An HTTP probe from the server’s network, with the image itself (curl is in it).
probe() { docker run --rm --network "$NET" --entrypoint curl "$IMAGE" -s -o /dev/null -w '%{http_code}' "$1" || true; }
ok=""
for _ in $(seq 1 60); do
  [ "$(probe "http://$SRV:8182/q/health/ready")" = 200 ] && { ok=1; break; }
  sleep 2
done
[ -n "$ok" ] || { docker logs "$SRV" 2>&1 | tail -40; echo "✘ /q/health/ready never 200"; exit 1; }
for file_or_url_path in started ready live; do
  c=$(probe "http://$SRV:8182/q/health/$file_or_url_path"); echo "  /q/health/$file_or_url_path : $c"; [ "$c" = 200 ] || exit 1
done
c=$(probe "http://$SRV:8181/api/catalog/v1/config?warehouse=graal"); echo "  /api/catalog/v1/config without a token: $c"
[ "$c" = 401 ] || { docker logs "$SRV" 2>&1 | tail -40; echo "✘ expected 401"; exit 1; }
c=$(probe "http://$SRV:8181/q/health"); echo "  /q/health on 8181: $c (not published)"
[ "$c" = 404 ] || { echo "✘ health must not answer on 8181"; exit 1; }
[ "$(docker exec "$SRV" id -u)" = 10000 ] || { echo "✘ the server does not run as 10000"; exit 1; }
v=$(docker logs "$SRV" 2>&1 | grep -aoE 'polaris-server [0-9][^ ]*' | head -1 || true)
echo "  server: ${v:-version not read}, uid 10000, read-only rootfs"
echo "SMOKE polaris OK"
