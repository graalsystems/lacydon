#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# trino smoke — the derived image starts as coordinator with a loaded Iceberg catalog (the plugin
# whose netty jars changed), answers a query, and no longer carries any netty 4.2.16.
# Usage: runtime-images/trino/smoke.sh <image>
set -euo pipefail
IMAGE=${1:?image}
NAME="smoke-trino-$$"
D="$(mktemp -d)"; trap 'docker rm -f "$NAME" >/dev/null 2>&1 || true; rm -rf "$D"' EXIT

leftovers=$(docker run --rm --entrypoint sh "$IMAGE" -c "find /usr/lib/trino -name '*netty*4.2.16*' | wc -l")
[ "$leftovers" = 0 ] || { echo "✘ netty 4.2.16 jars left: $leftovers"; exit 1; }
new_jars=$(docker run --rm --entrypoint sh "$IMAGE" -c "find /usr/lib/trino -name 'io.netty_*4.2.18.Final*.jar' | wc -l")
echo "jars netty 4.2.18 : $new_jars ; 4.2.16 : 0"
left=$(docker run --rm --entrypoint sh "$IMAGE" -c "find /usr/lib/trino -name '*httpclient5-5.6.2*' -o -name '*brotli4j*-1.23.0.jar' -o -name '*kafka-clients-4.3.1*' -o -name '*clickhouse*' | wc -l")
[ "$left" = 0 ] || { echo "✘ jars with a known CRITICAL CVE left: $left"; exit 1; }
[ "$(docker run --rm --entrypoint id "$IMAGE" -u)" = 1000 ] || { echo "✘ default uid ≠ 1000"; exit 1; }

# Iceberg catalog on a local file metastore: loads the iceberg plugin (and therefore its netty jars)
# without an external dependency.
mkdir -p "$D/catalog"
cat > "$D/catalog/iceberg.properties" <<'EOF'
connector.name=iceberg
iceberg.catalog.type=TESTING_FILE_METASTORE
hive.metastore.catalog.dir=local:///warehouse
fs.local.enabled=true
local.location=/tmp
EOF
chmod -R a+rX "$D"
docker run -d --name "$NAME" --cap-drop=ALL --security-opt=no-new-privileges \
  -v "$D/catalog/iceberg.properties:/etc/trino/catalog/iceberg.properties:ro" "$IMAGE" >/dev/null
for i in $(seq 1 60); do
  docker exec "$NAME" trino --execute "SELECT 1" >/dev/null 2>&1 && break
  sleep 3
done
docker exec "$NAME" trino --execute "SHOW CATALOGS" | grep -x '"iceberg"' >/dev/null || { docker logs "$NAME" | tail -30; echo "✘ iceberg catalog missing"; exit 1; }
docker exec "$NAME" trino --execute "CREATE SCHEMA iceberg.s"
docker exec "$NAME" trino --execute "CREATE TABLE iceberg.s.t AS SELECT 1 AS x UNION ALL SELECT 2"
r=$(docker exec "$NAME" trino --execute "SELECT sum(x) FROM iceberg.s.t")
[ "$r" = '"3"' ] || { echo "✘ Iceberg sum: $r"; exit 1; }
echo "Iceberg table written and read back: sum = 3"
echo "SMOKE trino OK"
