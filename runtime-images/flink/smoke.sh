#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Smoke of runtime-images/flink, under a simulated PSA restricted constraint (--cap-drop=ALL,
# no-new-privileges, WITHOUT --user) and readOnlyRootFilesystem (--read-only, /tmp as an executable tmpfs
# like an emptyDir: Iceberg/Parquet extract zstd-jni there, a noexec tmpfs would break it).
#   1. identity, tini as PID 1, curl, writes;
#   2. local mode of record §3.9: `flink run -t local` (in-process mini-cluster) on the
#      distribution's WordCount, counts checked;
#   3. jobmanager + taskmanager (start-foreground, commands of the distributed mode §3.9) with
#      FLINK_CONF_DIR mounted read only like the run's ConfigMap and the member-specific
#      values as -D; then an Iceberg table written and read back by the SQL client (hadoop catalog
#      on a local file: no catalog server here);
#   4. S3 plugin loaded: an s3:// path to a closed endpoint (--network none) fails in
#      S3AFileSystem, not on "no file system implementation for scheme 's3'".
# Usage: runtime-images/flink/smoke.sh [image]   (default graal-rt-test/flink:1.20.5)
set -euo pipefail

IMAGE=${1:-graal-rt-test/flink:1.20.5}
# Compilation JDK of the catalog proof program (outside the image; the same as beam-java/smoke.sh).
JDK=eclipse-temurin:17.0.20.1_1-jdk-noble@sha256:f40e36986cce86a25d83ee8fb53694b87675203c1b4741f70f65f881f43358bb
here=$(cd "$(dirname "$0")" && pwd)
RESTRICT=(--rm --cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only --tmpfs /tmp:exec --tmpfs /home/graal:uid=10001,gid=10001
    --tmpfs /workspace:uid=10001,gid=10001)
work=$(mktemp -d)
cid=""
trap '[ -n "$cid" ] && docker rm -f "$cid" >/dev/null 2>&1; rm -rf "$work"' EXIT

step() { printf '\n== %s\n' "$*"; }
fail() { echo "FAILED: $*" >&2; exit 1; }
quiet() { grep -v -E 'Unknown module: jdk.compiler|jline|dumb terminal|flink-sql-history' || true; }

step "default identity (without --user)"
ids=$(docker run "${RESTRICT[@]}" "$IMAGE" sh -c 'echo "$(id -u):$(id -g)"')
[ "$ids" = "10001:10001" ] || fail "uid:gid = $ids"
echo "uid:gid = $ids"

step "tini en PID 1, curl, version"
pid1=$(docker run "${RESTRICT[@]}" "$IMAGE" cat /proc/1/comm)
[ "$pid1" = tini ] || fail "PID 1 = $pid1"
docker run "${RESTRICT[@]}" "$IMAGE" curl --version | head -1
docker run "${RESTRICT[@]}" "$IMAGE" flink --version 2>&1 | quiet

step "writes: HOME, /tmp, /workspace yes; /opt/flink/lib and /opt/flink/plugins no"
docker run "${RESTRICT[@]}" "$IMAGE" sh -c \
    'touch "$HOME/x" /tmp/x /workspace/x && ! touch /opt/flink/lib/x 2>/dev/null \
     && ! touch /opt/flink/plugins/x 2>/dev/null && ls /opt/flink/plugins/s3-fs-hadoop && echo ok'

step "local mode (§3.9): flink run -t local, WordCount, read-only rootfs"
out=$(docker run "${RESTRICT[@]}" "${RO[@]}" "$IMAGE" bash -ec '
    printf "to be or not to be\nthat is the question to be\n" > /workspace/in.txt
    flink run -t local -c org.apache.flink.streaming.examples.wordcount.WordCount \
        /opt/flink/examples/streaming/WordCount.jar \
        --input /workspace/in.txt --output /workspace/out >/tmp/run.log 2>&1 \
        || { cat /tmp/run.log; exit 1; }
    grep -h "" $(find /workspace/out -type f) | sort')
echo "$out" | tail -4
for w in '(be,3)' '(to,3)' '(question,1)'; do grep -qxF "$w" <<<"$out" || fail "count $w missing"; done

step "jobmanager + taskmanager (§3.9) with FLINK_CONF_DIR read only, then Iceberg"
mkdir -p "$work/conf" "$work/sql"
tmp=$(docker create "$IMAGE"); docker cp -q "$tmp:/opt/flink/conf/." "$work/conf/"; docker rm "$tmp" >/dev/null
chmod -R a+rX "$work/conf"
cat > "$work/sql/iceberg.sql" <<'EOF'
SET 'execution.runtime-mode' = 'batch';
SET 'table.dml-sync' = 'true';
SET 'sql-client.execution.result-mode' = 'tableau';
CREATE CATALOG ice WITH ('type'='iceberg', 'catalog-type'='hadoop', 'warehouse'='file:///workspace/wh');
USE CATALOG ice;
CREATE DATABASE db;
CREATE TABLE db.words (id BIGINT, word STRING);
INSERT INTO db.words VALUES (1, 'to'), (2, 'be'), (3, 'to'), (4, 'be'), (5, 'be');
SELECT word, COUNT(*) AS n FROM db.words GROUP BY word;
EOF
chmod -R a+rX "$work/sql"
# jobmanager.sh takes a "-D" SEPARATED from its value: joined (-Dkey=value), it is read as the
# host name (the script's "legacy" path) and the jobmanager refuses to start. taskmanager.sh and
# standalone-job.sh do accept the joined form.
cid=$(docker run -d --cap-drop=ALL --security-opt=no-new-privileges "${RO[@]}" \
    -e FLINK_CONF_DIR=/opt/graal/conf/flink -e GRAAL_CPUS=2 -e GRAAL_MEMORY_MB=1024 \
    -v "$work/conf:/opt/graal/conf/flink:ro" -v "$work/sql:/sql:ro" \
    "$IMAGE" bash -c '
      jobmanager.sh start-foreground -D jobmanager.memory.process.size=${GRAAL_MEMORY_MB}m >/tmp/jm.log 2>&1 &
      taskmanager.sh start-foreground -Dtaskmanager.numberOfTaskSlots=$GRAAL_CPUS \
          -Dtaskmanager.memory.process.size=${GRAAL_MEMORY_MB}m >/tmp/tm.log 2>&1 &
      wait')
ok=""
for _ in $(seq 1 90); do
    if docker exec "$cid" curl -fsS localhost:8081/overview 2>/dev/null | grep -q '"slots-total":2'; then ok=1; break; fi
    sleep 1
done
[ -n "$ok" ] || { docker exec "$cid" tail -n 20 /tmp/jm.log /tmp/tm.log; fail "cluster not ready"; }
docker exec "$cid" curl -fsS localhost:8081/overview; echo
out=$(docker exec -e FLINK_CONF_DIR=/opt/graal/conf/flink "$cid" sql-client.sh -f /sql/iceberg.sql 2>&1 | quiet)
echo "$out" | tail -8
grep -qE '^\|\s+be \|\s+3 \|$' <<<"$out" || fail "Iceberg result"
docker exec "$cid" sh -c 'ls /workspace/wh/db/words/metadata/ && ls /workspace/wh/db/words/data/ | grep -c parquet'
docker rm -f "$cid" >/dev/null; cid=""

step "Iceberg 1.11.0 (aligned with Spark and Trino), AWS SDK of iceberg-aws-bundle 1.12.0"
docker run "${RESTRICT[@]}" "$IMAGE" sh -c 'ls /opt/flink/lib | grep -E "^iceberg-"' | tee "$work/iceberg-jars.txt"
grep -qx 'iceberg-flink-runtime-1.20-1.11.0.jar' "$work/iceberg-jars.txt" || fail "iceberg-flink-runtime 1.11.0 missing"
grep -qx 'iceberg-aws-bundle-1.12.0.jar' "$work/iceberg-jars.txt" || fail "iceberg-aws-bundle 1.12.0 (AWS SDK without CVE) missing"
[ "$(wc -l < "$work/iceberg-jars.txt")" = 2 ] || fail "another Iceberg version is lying around in lib/"
for j in apache-client-2.54.17 httpclient-4.5.14 httpcore-4.4.16 commons-codec-1.17.1; do
  docker run "${RESTRICT[@]}" "$IMAGE" test -s "/opt/flink/lib/$j.jar" || fail "$j missing (HTTP client of S3FileIO)"
done

# The `graal` catalog of a JOB (jar) by name (lot 0, 2026-10-19), as flink.run.sh sets it up:
# GRAAL_FLINK_CATALOG_SQL, a `CREATE CATALOG graal WITH (...)` of the form the init container generates,
# here on a local hadoop catalog (no REST server; the REST path, run token and delegated
# signing, is proven on k3d: docs/handoff/catalogue-moteurs.md). The job writes a row then counts.
step "graal catalog by name in a job (GRAAL_FLINK_CATALOG_SQL), read-only rootfs"
mkdir -p "$work/cg/classes" "$work/cg/files" "$work/cg/secrets/catalog"
tmp=$(docker create "$IMAGE"); docker cp -q "$tmp:/opt/flink/lib" "$work/cg/lib"; docker rm "$tmp" >/dev/null
cp "$here/smoke/GraalCatalog.java" "$here/smoke/S3FileIOProbe.java" "$work/cg/"
docker run --rm --user "$(id -u):$(id -g)" -v "$work/cg:/w" -w /w "$JDK" sh -ec '
    javac -d classes -cp "lib/*" GraalCatalog.java S3FileIOProbe.java
    jar --create --file files/catalogue-graal.jar -C classes .'
cat > "$work/cg/secrets/catalog/flink.sql" <<'EOF'
CREATE CATALOG `graal` WITH ('type'='iceberg', 'io-impl'='org.apache.iceberg.hadoop.HadoopFileIO', 'default-database'='t_smoke', 'catalog-type'='hadoop', 'warehouse'='file:///workspace/wh');
EOF
{ cat "$work/cg/secrets/catalog/flink.sql"
  printf '%s\n' "USE CATALOG graal;" "CREATE DATABASE IF NOT EXISTS t_smoke;" "CREATE TABLE t_smoke.measurements (v BIGINT);"; } > "$work/cg/files/init.sql"
chmod -R a+rX "$work/cg/secrets" "$work/cg/files"
out=$(docker run "${RESTRICT[@]}" "${RO[@]}" --network none --hostname localhost -v "$work/cg/files:/workspace/files:ro" \
    -v "$work/cg/secrets:/workspace/secrets:ro" -e GRAAL_FLINK_CATALOG_SQL=/workspace/secrets/catalog/flink.sql "$IMAGE" bash -ec '
    sql-client.sh -f /workspace/files/init.sql >/tmp/sql.log 2>&1 || { tail -n 30 /tmp/sql.log; exit 1; }
    for v in 4 5; do
      flink run -t local -c GraalCatalog /workspace/files/catalogue-graal.jar measurements $v >/tmp/run.log 2>&1 \
          || { tail -n 40 /tmp/run.log; exit 1; }
      grep "^GRAAL_FLINK" /tmp/run.log
    done')
echo "$out"
grep -q '^GRAAL_FLINK_CATALOG database=t_smoke$' <<<"$out" || fail "catalogue par GRAAL_FLINK_CATALOG_SQL"
grep -q '^GRAAL_FLINK_COUNT measurements 2$' <<<"$out" || fail "Iceberg counts (two rows written by two jobs)"

step "S3FileIO (Iceberg 1.11.0): S3 client with delegated signing built with the jars of lib/"
out=$(docker run "${RESTRICT[@]}" "${RO[@]}" --network none -v "$work/cg/files:/workspace/files:ro" "$IMAGE" \
    java -cp "/workspace/files/catalogue-graal.jar:/opt/flink/lib/*" S3FileIOProbe 2>&1 | grep -v SLF4J)
echo "$out"
grep -qx 'GRAAL_S3FILEIO s3' <<<"$out" || fail "S3FileIO cannot be built"

step "S3 plugin (flink-s3-fs-hadoop) loaded: failure expected INSIDE S3A, network cut"
cp -r "$work/conf" "$work/conf-s3"
printf 's3.endpoint: http://127.0.0.1:9\ns3.path.style.access: true\nfs.s3a.attempts.maximum: 1\nfs.s3a.retry.limit: 1\n' \
    >> "$work/conf-s3/config.yaml"
chmod -R a+rX "$work/conf-s3"
# --hostname localhost: without network, the container name does not resolve and Flink fails before S3.
out=$(docker run "${RESTRICT[@]}" "${RO[@]}" --network none --hostname localhost -e AWS_ACCESS_KEY_ID=smoke -e AWS_SECRET_ACCESS_KEY=smoke \
    -e FLINK_CONF_DIR=/opt/graal/conf/flink -v "$work/conf-s3:/opt/graal/conf/flink:ro" \
    "$IMAGE" timeout 90 flink run -t local /opt/flink/examples/streaming/WordCount.jar \
    --input s3://graal-smoke/in.txt 2>&1 || true)
grep -q "Could not find a file system implementation for scheme 's3'" <<<"$out" && fail "S3 plugin missing"
grep -m1 -E 's3a-file-system metrics system started|S3AFileSystem' <<<"$out" | cut -c1-160 \
    || fail "S3A not reached"
grep -m1 -i -E 'refused|Unable to execute HTTP request' <<<"$out" | cut -c1-200 || true

printf '\nSMOKE OK : %s\n' "$IMAGE"
