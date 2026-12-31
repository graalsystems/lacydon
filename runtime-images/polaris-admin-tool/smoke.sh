#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# polaris-admin-tool smoke — the derived image no longer carries a vulnerable ca-certificates or an eMudhra root
# (system store, PEM bundles, JRE cacerts), keeps the upstream identity, and does what the `bootstrap`
# initContainer of deploy/graal asks of it, in the same shape: against a throwaway PostgreSQL, schema and
# root principal of the POLARIS realm from a file (`-f`), TWO passes (idempotence), DEFAULT identity (no
# --user), read-only rootfs with /tmp as tmpfs (the chart’s emptyDir), no capability and no escalation.
#
# Usage: runtime-images/polaris-admin-tool/smoke.sh <image>
# No secret: the database password and the root secret are drawn at random on each pass and thrown away.
set -euo pipefail
IMAGE=${1:?image}
EXPECTED_CA=2026.2.92_v9.0.319-90.3.el9_8
PATTERN='emsign|emudhra|aaa certificate services'
ID="smoke-polaris-admin-$$"
NET="$ID"; PG="$ID-pg"
clean_up() { docker rm -f "$PG" >/dev/null 2>&1 || true; docker network rm "$NET" >/dev/null 2>&1 || true; }
trap clean_up EXIT

echo "• default identity and package"
[ "$(docker run --rm --entrypoint id "$IMAGE" -u)" = 10000 ] || { echo "✘ default uid ≠ 10000"; exit 1; }
[ "$(docker run --rm --entrypoint id "$IMAGE" -g)" = 10001 ] || { echo "✘ default gid ≠ 10001"; exit 1; }
ep=$(docker image inspect "$IMAGE" --format '{{json .Config.Entrypoint}}')
[ "$ep" = '["/opt/jboss/container/java/run/run-java.sh"]' ] || { echo "✘ entrypoint $ep"; exit 1; }
ca=$(docker run --rm --entrypoint rpm "$IMAGE" -q --qf '%{VERSION}-%{RELEASE}' ca-certificates)
[ "$ca" = "$EXPECTED_CA" ] || { echo "✘ ca-certificates $ca, expected $EXPECTED_CA"; exit 1; }
echo "  uid:gid 10000:10001, entrypoint $ep, ca-certificates $ca"

echo "• replaced libraries (upstream file name, content of the fixed version: Dockerfile, point 4)"
docker run --rm -i --workdir /deployments/lib/main --entrypoint sha256sum "$IMAGE" -c - <<'SUMS' || { echo "✘ library not replaced"; exit 1; }
bdef5f8841145cd76c4c605ff301bc840eea0d5292332b7b892a93316c0d8ee1  org.apache.httpcomponents.client5.httpclient5-5.6.3.jar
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

echo "• bootstrap, shape of the chart initContainer"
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
# The script of the `bootstrap` initContainer (deploy/graal/templates/polaris.yaml), POLARIS realm.
BOOTSTRAP='set -eu; umask 077; f=/tmp/root-credentials.yaml; s="$(head -c 16 /dev/urandom | od -An -tx1 | tr -d " \n")";
printf "%s:\n  client-id: root\n  client-secret: \"%s\"\n" POLARIS "${s}" > "${f}"; unset s; rc=0;
/opt/jboss/container/java/run/run-java.sh bootstrap -f "${f}" || rc=$?; rm -f "${f}"; exit "${rc}"'
for pass_name in 1 2; do
  output=$(docker run --rm --network "$NET" "${HARDENED[@]}" "${ENV[@]}" \
    --entrypoint /usr/bin/bash "$IMAGE" -c "$BOOTSTRAP" 2>&1) || { echo "$output" | tail -20; echo "✘ bootstrap $pass_name"; exit 1; }
  line=$(echo "$output" | grep -aiE 'bootstrap|realm' | tail -1 | cut -c1-160)
  echo "  bootstrap $pass_name: $line"
  case "$pass_name" in
    1) echo "$output" | grep -aqi 'Bootstrap completed successfully' || { echo "✘ first pass without 'Bootstrap completed successfully'"; exit 1; } ;;
    2) echo "$output" | grep -aqiE 'already bootstrapped' || { echo "✘ second pass: the bootstrap is not idempotent"; exit 1; } ;;
  esac
done
t=$(docker exec "$PG" psql -U polaris -d polaris -Atc "select count(*) from information_schema.tables where table_schema not in ('pg_catalog','information_schema')")
echo "  tables created by the tool: $t"
[ "$t" -gt 0 ] || { echo "✘ no schema created"; exit 1; }
echo "SMOKE polaris-admin-tool OK"
