#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — polars-duckdb, under a simulated PSA restricted constraint.
#
#   runtime-images/polars-duckdb/smoke.sh [image]     (default: graal-rt-test/polars-duckdb:1.0.0)
#
# Never --user: we prove the DEFAULT identity (10001). Always --cap-drop=ALL
# --security-opt=no-new-privileges, and read-only rootfs (--read-only, tmpfs on HOME and /tmp).
#
# What is verified:
# - identity, tini as PID 1 (exit code passed through), curl, polars and duckdb versions, httpfs
#   extension LOADED from GRAAL_DUCKDB_EXTENSION_DIRECTORY without network (--network none);
# - pipelines EXPORTED by the low-code engine (lowcode/, `polars` and `duckdb`): the same DAG
#   (CSV read → filter → aggregation → CSV write) run as the run does it (python.run.sh:
#   `pip3 install --no-index -r requirements.txt`, then `python3 src/code.py`), first on a local
#   CSV (--network none), then on a local MinIO (S3 read and write, keys drawn at random,
#   passed through the AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY / AWS_ENDPOINT_URL environment as
#   graal-api sets them); result compared line by line with the expected one.
#
# Host dependencies: docker, uv (the low-code engine generates the archives), openssl.
# Images: MinIO and its mc client (Chainguard, pinned by digest below). Docker Desktop without DNS in
# container networks: MinIO is reached by its ADDRESS on the smoke network, not by its name.
set -euo pipefail

IMAGE="${1:-graal-rt-test/polars-duckdb:1.0.0}"
HERE="$(cd "$(dirname "$0")" && pwd)"
LOWCODE="$(cd "$HERE/../../lowcode" && pwd)"
# minio/minio and minio/mc have left Docker Hub (401, read on 2026-11-04): Chainguard images, pinned.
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
expect() { if [ "$2" = "$3" ]; then pass "$1 = $3"; else ko "$1: expected [$2], got [$3]"; fi; }
run() { docker run --rm "${PSA[@]}" "$@"; }

# ── 1. The image itself ───────────────────────────────────────────────────────
expect "default uid" "10001" "$(run "${RO[@]}" "$IMAGE" id -u)"
expect "PID 1" "tini" "$(run "${RO[@]}" "$IMAGE" sh -c 'cat /proc/1/comm')"
set +e
run "${RO[@]}" "$IMAGE" python3 -c 'import sys; sys.exit(7)'
code=$?
set -e
expect "exit code passed through by tini" "7" "$code"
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
expect "polars, duckdb, httpfs loaded without network" "1.44.2 1.5.6 True" "$versions"

# ── 2. The archives exported by the low-code engine ───────────────────────────
# Same DAG for both languages; `storage` = local or s3. Local paths are those of the
# container (/workspace, the run volume).
cat > "$WORK/export.py" <<'EOF'
import io
import sys
import zipfile

from etl.dag.schemas.dag import Dag
from etl.dag.schemas.enums import LanguageType

language, storage, out = sys.argv[1], sys.argv[2], sys.argv[3]
if storage == "s3":
    connector = {"type": "s3", "options": {"bucket": "smoke", "endpoint": "${AWS_ENDPOINT_URL}"}}
    source, target = "raw/sales", "clean/by_region"
else:
    connector = {"type": "local"}
    source, target = "/workspace/data/ventes", "/workspace/data/by_region"
structure = [{"name": "region", "type": "str"}, {"name": "ville", "type": "str"},
             {"name": "qte", "type": "double"}]
dag = {"id": "smoke", "tasks": [
    {"id": "read", "type": "read", "params": {"type": "file", "connector": connector,
     "structure": structure, "object": {"type": "csv", "header": True, "path": source}}},
    {"id": "keep", "type": "filter", "dependency": ["read"],
     "params": {"type": "greater", "left": "qte", "right": "1"}},
    {"id": "sum", "type": "aggregation", "dependency": ["keep"],
     "params": {"group_columns": ["region"], "aggregations": [{"type": "sum", "columns": ["qte"]}]}},
    {"id": "ecrire", "type": "write", "dependency": ["sum"], "params": {"type": "file",
     "connector": connector, "object": {"type": "csv", "header": True, "path": target}}},
    {"id": "ecrire_parquet", "type": "write", "dependency": ["sum"], "params": {"type": "file",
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

# A CSV output, without header, quotes and ".0" removed, sorted.
normalize() { tail -n +2 | sed -E 's/^"(.*)",/\1,/; s/\.0$//' | sort; }

for language in polars duckdb; do
  for storage in local s3; do
    mkdir -p "$WORK/$language-$storage/data"
    (cd "$LOWCODE" && uv run --quiet python "$WORK/export.py" "$language" "$storage" "$WORK/$language-$storage")
  done
done
LAUNCH='set -e; pip3 install --no-index -r /workspace/requirements.txt >/dev/null; python3 /workspace/src/code.py'

# ── 3. Local, without network, like a run (the code in /workspace) ────────────
for language in polars duckdb; do
  dir="$WORK/$language-local"
  cp "$WORK/ventes.csv" "$dir/data/ventes.csv"
  chmod -R a+rwX "$dir"
  if run "${RO[@]}" --network none -v "$dir:/workspace" "$IMAGE" sh -c "$LAUNCH"; then
    expect "$language local: sum by region" "$EXPECTED" "$(normalize < "$dir/data/by_region.csv")"
  else
    ko "$language local: the exported pipeline failed"
  fi
done

# ── 4. MinIO: S3 read and write ───────────────────────────────────────────────
KEY_ID="smoke$(openssl rand -hex 6)"
PRIVATE_KEY="$(openssl rand -hex 20)"
docker network create "$NET" >/dev/null
docker run -d --name "$MINIO" --network "$NET" -e "MINIO_ROOT_USER=${KEY_ID}" \
  -e "MINIO_ROOT_PASSWORD=${PRIVATE_KEY}" "$MINIO_IMAGE" server /data >/dev/null
MINIO_IP="$(docker inspect -f "{{(index .NetworkSettings.Networks \"$NET\").IPAddress}}" "$MINIO")"
ENDPOINT="http://$MINIO_IP:9000"
mc() {
  # Under the uid of the caller: $WORK is 0700, and the copies it writes there are chmod-ed below.
  docker run --rm --user "$(id -u):$(id -g)" -e MC_CONFIG_DIR=/tmp/.mc --network "$NET" -v "$WORK:/work" \
    -e "MC_HOST_s=http://${KEY_ID}:${PRIVATE_KEY}@$MINIO_IP:9000" "$MC_IMAGE" "$@"
}
for _ in $(seq 1 30); do mc ls s >/dev/null 2>&1 && break; sleep 1; done
mc mb s/smoke >/dev/null
mc cp /work/ventes.csv s/smoke/raw/sales.csv >/dev/null

for language in polars duckdb; do
  dir="$WORK/$language-s3"
  chmod -R a+rwX "$dir"
  mc rm --force s/smoke/clean/by_region.csv s/smoke/clean/by_region.parquet >/dev/null 2>&1 || true
  if run "${RO[@]}" --network "$NET" -v "$dir:/workspace" \
       -e "AWS_ACCESS_KEY_ID=${KEY_ID}" -e "AWS_SECRET_ACCESS_KEY=${PRIVATE_KEY}" \
       -e "AWS_ENDPOINT_URL=$ENDPOINT" "$IMAGE" sh -c "$LAUNCH"; then
    mc cp s/smoke/clean/by_region.csv "/work/$language-s3.csv" >/dev/null
    expect "$language S3 (MinIO): sum by region" "$EXPECTED" "$(normalize < "$WORK/$language-s3.csv")"
    # The Parquet written to S3, read back off the network by the image (polars).
    mc cp s/smoke/clean/by_region.parquet "/work/$language-s3.parquet" >/dev/null
    chmod a+r "$WORK/$language-s3.parquet"
    lines="$(run "${RO[@]}" --network none -v "$WORK/$language-s3.parquet:/tmp/p.parquet:ro" "$IMAGE" \
      python3 -c 'import polars as pl; print(pl.read_parquet("/tmp/p.parquet").height)')"
    expect "$language S3 (MinIO): Parquet written then read back" "2" "$lines"
  else
    ko "$language S3 (MinIO): the exported pipeline failed"
  fi
done

# No key in the archives: they come from the container environment.
if grep -rqs -e "${PRIVATE_KEY}" -e "${KEY_ID}" "$WORK/polars-s3" "$WORK/duckdb-s3"; then
  ko "a key is written in an archive"
else
  pass "no key in the archives"
fi

if [ "$fail" -ne 0 ]; then echo "SMOKE polars-duckdb KO"; exit 1; fi
echo "SMOKE polars-duckdb OK"
