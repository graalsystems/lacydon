#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — spark-py, under a simulated PSA restricted constraint.
#
#   runtime-images/spark-py/smoke.sh [image]      (default: graal-rt-test/spark-py:3.5.9)
#
# Never --user: we prove the DEFAULT identity (10001). Always
# --cap-drop=ALL --security-opt=no-new-privileges. spark-submit runs with
# --read-only and tmpfs on HOME, /tmp and /workspace (the pod’s emptyDir volumes, §2.6),
# current directory /workspace.
#
# What is verified: identity, tini as PID 1 and exit code passed through, curl, Java 17;
# then a real `spark-submit --master local[2]` (command of §3.3) that:
#   1. WRITES an Iceberg table into a local catalog (hadoop type, warehouse under
#      /tmp) in SQL — CREATE + two INSERTs —, then a second one through the DataFrameWriterV2 API;
#   2. READS it back (aggregates, `snapshots` metadata table);
#   3. verifies the loaded Iceberg version (1.11.0) and the Spark one (3.5.9);
#   4. loads S3AFileSystem (hadoop-aws + SDK on the classpath; no real bucket);
#   5. does a toPandas() (Arrow).
#
# Host dependencies: docker.
set -euo pipefail

IMAGE="${1:-graal-rt-test/spark-py:3.5.9}"
PSA=(--cap-drop=ALL --security-opt=no-new-privileges)
RO=(--read-only
    --tmpfs /tmp:rw,exec,nosuid,mode=1777,size=2g
    --tmpfs /home/graal:rw,exec,nosuid,mode=1777
    --tmpfs /workspace:rw,exec,nosuid,mode=1777
    -w /workspace)

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

fail=0
pass() { printf 'PASS  %s\n' "$1"; }
ko()   { printf 'FAIL  %s\n' "$1"; fail=1; }
expect() { if [ "$2" = "$3" ]; then pass "$1 = $3"; else ko "$1: expected [$2], got [$3]"; fi; }
run() { docker run --rm "${PSA[@]}" "$@"; }

cat > "$WORK/smoke.py" <<'EOF'
from pyspark.sql import SparkSession

spark = SparkSession.builder.appName("graal-smoke-iceberg").getOrCreate()
jvm = spark.sparkContext._jvm
print(f"RESULT spark={spark.version}")
print(f"RESULT iceberg={jvm.org.apache.iceberg.IcebergBuild.version()}")

spark.sql("CREATE NAMESPACE IF NOT EXISTS local.smoke")
spark.sql("CREATE TABLE local.smoke.t (id BIGINT, grp STRING) USING iceberg")
spark.sql("INSERT INTO local.smoke.t VALUES (1, 'a'), (2, 'b'), (3, 'a')")
spark.sql("INSERT INTO local.smoke.t VALUES (4, 'b')")
n, s = spark.sql("SELECT count(*), sum(id) FROM local.smoke.t").first()
by_group = {r["grp"]: r["s"] for r in
              spark.sql("SELECT grp, sum(id) AS s FROM local.smoke.t GROUP BY grp").collect()}
snaps = spark.sql("SELECT count(*) FROM local.smoke.t.snapshots").first()[0]
fmt = [r for r in spark.sql("SHOW TBLPROPERTIES local.smoke.t").collect() if r[0] == "format-version"]
print(f"RESULT lines={n}")
print(f"RESULT amount_sum={s}")
print(f"RESULT group_sums={by_group['a']},{by_group['b']}")
print(f"RESULT snapshots={snaps}")
print(f"RESULT format={fmt[0][1] if fmt else '?'}")

df = spark.range(0, 1000).selectExpr("id", "id % 7 AS m")
df.writeTo("local.smoke.t2").using("iceberg").create()
m = spark.table("local.smoke.t2").where("m = 3").count()
print(f"RESULT t2_m3={m}")

cls = jvm.java.lang.Class.forName("org.apache.hadoop.fs.s3a.S3AFileSystem")
print(f"RESULT s3a={cls.getName()}")

pdf = spark.table("local.smoke.t").orderBy("id").toPandas()
print(f"RESULT pandas={','.join(str(v) for v in pdf['id'])}")
spark.stop()
EOF
chmod 0644 "$WORK/smoke.py"

echo "== $IMAGE"

# 1. Identity, PID 1, exit code, curl, Java -------------------------------------
expect "id -u (default)" 10001 "$(run "$IMAGE" id -u)"
expect "id -g (default)" 10001 "$(run "$IMAGE" id -g)"
expect "PID 1" tini "$(run "$IMAGE" cat /proc/1/comm)"
# tini -> /opt/entrypoint.sh (upstream, pass-through mode) -> the command, child of tini.
expect "command is a direct child of tini" 1 "$(run "$IMAGE" sh -c 'awk "/^PPid:/ { print \$2 }" /proc/$$/status')"
set +e; run "$IMAGE" sh -c 'exit 5'; rc=$?; set -e
expect "exit code passed through by tini" 5 "$rc"
v="$(run "$IMAGE" curl --version | head -1 | cut -d' ' -f2)"
if [ -n "$v" ]; then pass "curl present ($v)"; else ko "curl missing"; fi
expect "Java (major)" 17 "$(run "$IMAGE" sh -c 'java -version 2>&1 | head -1' | sed -E 's/.*"([0-9]+)\..*/\1/')"
expect "/ not writable (rootfs RW)" refuse \
  "$(run "$IMAGE" sh -c 'touch /x 2>/dev/null && echo written || echo refuse')"
expect "/opt/spark jars not writable" refuse \
  "$(run "$IMAGE" sh -c 'touch /opt/spark/jars/x 2>/dev/null && echo written || echo refuse')"
# PostgreSQL JDBC driver of the low-code SQL connectors (2026-10-02): present, and the JVM loads it.
expect "PostgreSQL JDBC driver present" 1 "$(run "$IMAGE" sh -c 'ls /opt/spark/jars | grep -c "^postgresql-42\.7\.13\.jar$"')"
# Isolated Hive 3.1.3 client (Hive 4.x metastore): 24 readable jars, links to /opt/spark/jars resolved, off the classpath.
expect "Hive 3.1 client: readable jars" 24 "$(run "$IMAGE" sh -c 'n=0; for f in /opt/graal/hive-3.1/*.jar; do [ -r "$f" ] && n=$((n+1)); done; echo $n')"
expect "Hive 3.1 client: off the Spark classpath" 0 "$(run "$IMAGE" sh -c 'ls /opt/spark/jars | grep -c -E "^(hive-(exec|common|serde|shims|standalone-metastore).*-3\.1\.3|calcite-core).*\.jar$"')"
expect "org.postgresql.Driver loadable" ok \
  "$(run "$IMAGE" sh -c 'unzip -l /opt/spark/jars/postgresql-42.7.13.jar org/postgresql/Driver.class >/dev/null 2>&1 && echo ok || (jar tf /opt/spark/jars/postgresql-42.7.13.jar 2>/dev/null | grep -qx org/postgresql/Driver.class && echo ok) || echo absent')"

# 2. local spark-submit, Iceberg written then read back, frozen rootfs ----------
set +e
out="$(run "${RO[@]}" -v "$WORK/smoke.py:/opt/smoke/smoke.py:ro" "$IMAGE" \
  /opt/spark/bin/spark-submit --master "local[2]" \
    --conf spark.sql.extensions=org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions \
    --conf spark.sql.catalog.local=org.apache.iceberg.spark.SparkCatalog \
    --conf spark.sql.catalog.local.type=hadoop \
    --conf spark.sql.catalog.local.warehouse=file:///tmp/iceberg-warehouse \
    --conf spark.ui.enabled=false \
    /opt/smoke/smoke.py 2>&1)"
rc=$?
set -e
printf '%s\n' "$out" | sed -n 's/^RESULT /      /p'
expect "spark-submit (rootfs RO) code" 0 "$rc"
[ "$rc" -eq 0 ] || printf '%s\n' "$out" | grep -v ' INFO ' | tail -40
get() { printf '%s\n' "$out" | sed -n "s/^RESULT $1=//p"; }
expect "Spark version" 3.5.9 "$(get spark)"
expect "loaded Iceberg version" 1.11.0 "$(get iceberg)"
expect "iceberg: rows read back" 4 "$(get lines)"
expect "iceberg: sum" 10 "$(get amount_sum)"
expect "iceberg: sums per group a,b" "4,6" "$(get group_sums)"
expect "iceberg: snapshots (2 INSERT)" 2 "$(get snapshots)"
expect "iceberg: DataFrameWriterV2 table read back (m=3)" 143 "$(get t2_m3)"
expect "S3AFileSystem loaded" org.apache.hadoop.fs.s3a.S3AFileSystem "$(get s3a)"
expect "toPandas()" "1,2,3,4" "$(get pandas)"
f="$(get format)"
if [ -n "$f" ]; then pass "table format-version = $f"; else ko "unreadable format-version"; fi

# 3. Lineage: the OpenLineage listener (ADR 0105, lot H9), file transport, like lineage.spark.sh.ftl ----------
expect "openlineage-spark jar present" 1 "$(run "$IMAGE" sh -c 'ls /opt/spark/jars | grep -c "^openlineage-spark_2\.12-1\.54\.0\.jar$"')"
set +e
ol="$(run "${RO[@]}" -v "$WORK/smoke.py:/opt/smoke/smoke.py:ro" "$IMAGE" sh -c '
  mkdir -p /tmp/graal-lineage
  /opt/spark/bin/spark-submit --master "local[2]" \
    --conf spark.extraListeners=io.openlineage.spark.agent.OpenLineageSparkListener \
    --conf spark.openlineage.transport.type=file \
    --conf spark.openlineage.transport.location=/tmp/graal-lineage/events.jsonl \
    --conf spark.openlineage.namespace=smoke \
    --conf spark.sql.extensions=org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions \
    --conf spark.sql.catalog.local=org.apache.iceberg.spark.SparkCatalog \
    --conf spark.sql.catalog.local.type=hadoop \
    --conf spark.sql.catalog.local.warehouse=file:///tmp/iceberg-warehouse \
    --conf spark.ui.enabled=false \
    /opt/smoke/smoke.py >/dev/null 2>&1
  echo "COMPLETE=$(grep -c "\"eventType\":\"COMPLETE\"" /tmp/graal-lineage/events.jsonl)"
  echo "OUTPUTS=$(grep "\"eventType\":\"COMPLETE\"" /tmp/graal-lineage/events.jsonl | grep -c "\"outputs\":\[{")"' 2>&1)"
set -e
c="$(printf '%s\n' "$ol" | sed -n 's/^COMPLETE=//p')"
o="$(printf '%s\n' "$ol" | sed -n 's/^OUTPUTS=//p')"
if [ "${c:-0}" -ge 1 ]; then pass "OpenLineage: $c COMPLETE event(s) written (file transport)"; else ko "OpenLineage: no COMPLETE"; fi
if [ "${o:-0}" -ge 1 ]; then pass "OpenLineage: $o COMPLETE with outputs (Iceberg write)"; else ko "OpenLineage: no output"; fi

echo
if [ "$fail" -eq 0 ]; then echo "SMOKE OK  $IMAGE"; else echo "SMOKE KO  $IMAGE"; fi
exit "$fail"
