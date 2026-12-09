#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke trino — l'image dérivée démarre en coordinateur avec un catalogue Iceberg chargé (le greffon
# dont les jars netty ont changé), répond à une requête, et ne porte plus aucun netty 4.2.16.
# Usage : runtime-images/trino/smoke.sh <image>
set -euo pipefail
IMAGE=${1:?image}
NOM="smoke-trino-$$"
D="$(mktemp -d)"; trap 'docker rm -f "$NOM" >/dev/null 2>&1 || true; rm -rf "$D"' EXIT

restes=$(docker run --rm --entrypoint sh "$IMAGE" -c "find /usr/lib/trino -name '*netty*4.2.16*' | wc -l")
[ "$restes" = 0 ] || { echo "✘ $restes jar(s) netty 4.2.16 restant(s)"; exit 1; }
neufs=$(docker run --rm --entrypoint sh "$IMAGE" -c "find /usr/lib/trino -name 'io.netty_*4.2.18.Final*.jar' | wc -l")
echo "jars netty 4.2.18 : $neufs ; 4.2.16 : 0"
[ "$(docker run --rm --entrypoint id "$IMAGE" -u)" = 1000 ] || { echo "✘ uid par défaut ≠ 1000"; exit 1; }

# Catalogue Iceberg sur un métastore fichier local : charge le greffon iceberg (et donc ses jars netty)
# sans dépendance externe.
mkdir -p "$D/catalog"
cat > "$D/catalog/iceberg.properties" <<'EOF'
connector.name=iceberg
iceberg.catalog.type=TESTING_FILE_METASTORE
hive.metastore.catalog.dir=local:///warehouse
fs.local.enabled=true
local.location=/tmp
EOF
chmod -R a+rX "$D"
docker run -d --name "$NOM" --cap-drop=ALL --security-opt=no-new-privileges \
  -v "$D/catalog/iceberg.properties:/etc/trino/catalog/iceberg.properties:ro" "$IMAGE" >/dev/null
for i in $(seq 1 60); do
  docker exec "$NOM" trino --execute "SELECT 1" >/dev/null 2>&1 && break
  sleep 3
done
docker exec "$NOM" trino --execute "SHOW CATALOGS" | grep -qx '"iceberg"' || { docker logs "$NOM" | tail -30; echo "✘ catalogue iceberg absent"; exit 1; }
docker exec "$NOM" trino --execute "CREATE SCHEMA iceberg.s"
docker exec "$NOM" trino --execute "CREATE TABLE iceberg.s.t AS SELECT 1 AS x UNION ALL SELECT 2"
r=$(docker exec "$NOM" trino --execute "SELECT sum(x) FROM iceberg.s.t")
[ "$r" = '"3"' ] || { echo "✘ somme Iceberg : $r"; exit 1; }
echo "table Iceberg écrite et relue : sum = 3"
echo "SMOKE trino OK"
