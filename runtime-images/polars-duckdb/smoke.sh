#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — polars-duckdb, sous contrainte PSA restricted simulée.
#
#   runtime-images/polars-duckdb/smoke.sh [image]     (défaut : graal-rt-test/polars-duckdb:1.0.0)
#
# Jamais de --user : on prouve l'identité PAR DÉFAUT (10001). Toujours --cap-drop=ALL
# --security-opt=no-new-privileges, et rootfs en lecture seule (--read-only, tmpfs sur HOME et /tmp).
#
# Ce qui est vérifié :
# - identité, tini en PID 1 (code de sortie rendu), curl, versions de polars et duckdb, extension
#   httpfs CHARGÉE depuis GRAAL_DUCKDB_EXTENSION_DIRECTORY sans réseau (--network none) ;
# - des pipelines EXPORTÉS par le moteur low-code (lowcode/, `polars` et `duckdb`) : le même DAG
#   (lecture CSV → filtre → agrégation → écriture CSV) lancé comme le fait le run (python.run.sh :
#   `pip3 install --no-index -r requirements.txt`, puis `python3 src/code.py`), d'abord sur un CSV
#   local (--network none), puis sur un MinIO local (lecture et écriture S3, clés tirées au hasard,
#   passées par l'environnement AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY / AWS_ENDPOINT_URL comme
#   graal-api les pose) ; résultat comparé ligne à ligne à l'attendu.
#
# Dépendances hôte : docker, uv (le moteur low-code génère les archives), openssl.
# Images : MinIO et son client mc (Chainguard, épinglées par digest ci-dessous). Docker Desktop sans DNS dans les
# réseaux de conteneurs : MinIO est joint par son ADRESSE sur le réseau du smoke, pas par son nom.
set -euo pipefail

IMAGE="${1:-graal-rt-test/polars-duckdb:1.0.0}"
HERE="$(cd "$(dirname "$0")" && pwd)"
LOWCODE="$(cd "$HERE/../../lowcode" && pwd)"
# minio/minio et minio/mc ont quitté Docker Hub (401, relevé le 2026-11-04) : images Chainguard, épinglées.
MINIO_IMAGE="cgr.dev/chainguard/minio@sha256:3c60a2a8c4d33409a9bc7a623a7fcbfb4605adc3d89422d2f53b3f673a6e5597"
MC_IMAGE="cgr.dev/chainguard/minio-client@sha256:1dccd2a6fd59914a98ac2d9dad95e552c91243cb0bd7242aaa224802df4b3432"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,nosuid,mode=1777
    --tmpfs /home/graal:rw,exec,nosuid,mode=1777)

WORK="$(mktemp -d)"
NET="smoke-polars-duckdb-$$"
MINIO="smoke-minio-$$"
cleanup() {
  docker rm -f "$MINIO" >/dev/null 2>&1 || true
  docker network rm "$NET" >/dev/null 2>&1 || true
  rm -rf "$WORK"
}
trap cleanup EXIT

fail=0
pass() { printf 'PASS  %s\n' "$1"; }
ko()   { printf 'FAIL  %s\n' "$1"; fail=1; }
expect() { if [ "$2" = "$3" ]; then pass "$1 = $3"; else ko "$1 : attendu [$2], obtenu [$3]"; fi; }
run() { docker run --rm "${PSA[@]}" "$@"; }

# ── 1. L'image elle-même ──────────────────────────────────────────────────────
expect "uid par défaut" "10001" "$(run "${RO[@]}" "$IMAGE" id -u)"
expect "PID 1" "tini" "$(run "${RO[@]}" "$IMAGE" sh -c 'cat /proc/1/comm')"
set +e
run "${RO[@]}" "$IMAGE" python3 -c 'import sys; sys.exit(7)'
code=$?
set -e
expect "code de sortie relayé par tini" "7" "$code"
if run "${RO[@]}" "$IMAGE" sh -c 'set -e; curl --version | head -1' >/dev/null; then pass "curl"; else ko "curl"; fi
cat > "$WORK/versions.py" <<'EOF'
import os

import duckdb
import polars

c = duckdb.connect(config={"extension_directory": os.environ["GRAAL_DUCKDB_EXTENSION_DIRECTORY"],
                           "autoinstall_known_extensions": False})
c.execute("LOAD httpfs")
loaded = c.sql("select loaded from duckdb_extensions() where extension_name = 'httpfs'").fetchone()[0]
print(polars.__version__, duckdb.__version__, loaded)
EOF
versions="$(run "${RO[@]}" --network none -v "$WORK/versions.py:/tmp/versions.py:ro" "$IMAGE" python3 /tmp/versions.py)"
expect "polars, duckdb, httpfs chargé hors réseau" "1.44.2 1.5.6 True" "$versions"

# ── 2. Les archives exportées par le moteur low-code ──────────────────────────
# Même DAG pour les deux langages ; `storage` = local ou s3. Les chemins locaux sont ceux du
# conteneur (/workspace, le volume du run).
cat > "$WORK/export.py" <<'EOF'
import io
import sys
import zipfile

from etl.dag.schemas.dag import Dag
from etl.dag.schemas.enums import LanguageType

language, storage, out = sys.argv[1], sys.argv[2], sys.argv[3]
if storage == "s3":
    connector = {"type": "s3", "options": {"bucket": "smoke", "endpoint": "${AWS_ENDPOINT_URL}"}}
    source, target = "brut/ventes", "propre/par_region"
else:
    connector = {"type": "local"}
    source, target = "/workspace/data/ventes", "/workspace/data/par_region"
structure = [{"name": "region", "type": "str"}, {"name": "ville", "type": "str"},
             {"name": "qte", "type": "double"}]
dag = {"id": "smoke", "tasks": [
    {"id": "lire", "type": "read", "params": {"type": "file", "connector": connector,
     "structure": structure, "object": {"type": "csv", "header": True, "path": source}}},
    {"id": "garder", "type": "filter", "dependency": ["lire"],
     "params": {"type": "greater", "left": "qte", "right": "1"}},
    {"id": "somme", "type": "aggregation", "dependency": ["garder"],
     "params": {"group_columns": ["region"], "aggregations": [{"type": "sum", "columns": ["qte"]}]}},
    {"id": "ecrire", "type": "write", "dependency": ["somme"], "params": {"type": "file",
     "connector": connector, "object": {"type": "csv", "header": True, "path": target}}},
    {"id": "ecrire_parquet", "type": "write", "dependency": ["somme"], "params": {"type": "file",
     "connector": connector, "object": {"type": "parquet", "path": target}}},
]}
content = Dag.model_validate(dag).get_zipped_code(LanguageType(language)).getvalue()
zipfile.ZipFile(io.BytesIO(content)).extractall(out)
EOF
{
  echo 'region,ville,qte'
  echo 'Bretagne,Rennes,3'
  echo 'Bretagne,Brest,1'
  echo "\"Provence-Alpes-Côte d'Azur\",Nice,5"
  echo "\"Provence-Alpes-Côte d'Azur\",Toulon,2"
} > "$WORK/ventes.csv"
EXPECTED="$(printf '%s\n' 'Bretagne,3' "Provence-Alpes-Côte d'Azur,7")"

# Une sortie CSV, sans en-tête, guillemets et « .0 » retirés, triée.
normalize() { tail -n +2 | sed -E 's/^"(.*)",/\1,/; s/\.0$//' | sort; }

for language in polars duckdb; do
  for storage in local s3; do
    mkdir -p "$WORK/$language-$storage/data"
    (cd "$LOWCODE" && uv run --quiet python "$WORK/export.py" "$language" "$storage" "$WORK/$language-$storage")
  done
done
LAUNCH='set -e; pip3 install --no-index -r /workspace/requirements.txt >/dev/null; python3 /workspace/src/code.py'

# ── 3. Local, sans réseau, comme un run (le code dans /workspace) ─────────────
for language in polars duckdb; do
  dir="$WORK/$language-local"
  cp "$WORK/ventes.csv" "$dir/data/ventes.csv"
  chmod -R a+rwX "$dir"
  if run "${RO[@]}" --network none -v "$dir:/workspace" "$IMAGE" sh -c "$LAUNCH"; then
    expect "$language local : somme par région" "$EXPECTED" "$(normalize < "$dir/data/par_region.csv")"
  else
    ko "$language local : le pipeline exporté a échoué"
  fi
done

# ── 4. MinIO : lecture et écriture S3 ─────────────────────────────────────────
CLE_ID="smoke$(openssl rand -hex 6)"
CLE_PRIVEE="$(openssl rand -hex 20)"
docker network create "$NET" >/dev/null
docker run -d --name "$MINIO" --network "$NET" -e "MINIO_ROOT_USER=${CLE_ID}" \
  -e "MINIO_ROOT_PASSWORD=${CLE_PRIVEE}" "$MINIO_IMAGE" server /data >/dev/null
MINIO_IP="$(docker inspect -f "{{(index .NetworkSettings.Networks \"$NET\").IPAddress}}" "$MINIO")"
ENDPOINT="http://$MINIO_IP:9000"
mc() {
  docker run --rm --network "$NET" -v "$WORK:/work" \
    -e "MC_HOST_s=http://${CLE_ID}:${CLE_PRIVEE}@$MINIO_IP:9000" "$MC_IMAGE" "$@"
}
for _ in $(seq 1 30); do mc ls s >/dev/null 2>&1 && break; sleep 1; done
mc mb s/smoke >/dev/null
mc cp /work/ventes.csv s/smoke/brut/ventes.csv >/dev/null

for language in polars duckdb; do
  dir="$WORK/$language-s3"
  chmod -R a+rwX "$dir"
  mc rm --force s/smoke/propre/par_region.csv s/smoke/propre/par_region.parquet >/dev/null 2>&1 || true
  if run "${RO[@]}" --network "$NET" -v "$dir:/workspace" \
       -e "AWS_ACCESS_KEY_ID=${CLE_ID}" -e "AWS_SECRET_ACCESS_KEY=${CLE_PRIVEE}" \
       -e "AWS_ENDPOINT_URL=$ENDPOINT" "$IMAGE" sh -c "$LAUNCH"; then
    mc cp s/smoke/propre/par_region.csv "/work/$language-s3.csv" >/dev/null
    expect "$language S3 (MinIO) : somme par région" "$EXPECTED" "$(normalize < "$WORK/$language-s3.csv")"
    # Le Parquet écrit sur S3, relu hors réseau par l'image (polars).
    mc cp s/smoke/propre/par_region.parquet "/work/$language-s3.parquet" >/dev/null
    chmod a+r "$WORK/$language-s3.parquet"
    lignes="$(run "${RO[@]}" --network none -v "$WORK/$language-s3.parquet:/tmp/p.parquet:ro" "$IMAGE" \
      python3 -c 'import polars as pl; print(pl.read_parquet("/tmp/p.parquet").height)')"
    expect "$language S3 (MinIO) : Parquet écrit puis relu" "2" "$lignes"
  else
    ko "$language S3 (MinIO) : le pipeline exporté a échoué"
  fi
done

# Aucune clé dans les archives : elles viennent de l'environnement du conteneur.
if grep -rqs -e "${CLE_PRIVEE}" -e "${CLE_ID}" "$WORK/polars-s3" "$WORK/duckdb-s3"; then
  ko "une clé est écrite dans une archive"
else
  pass "aucune clé dans les archives"
fi

if [ "$fail" -ne 0 ]; then echo "SMOKE polars-duckdb KO"; exit 1; fi
echo "SMOKE polars-duckdb OK"
