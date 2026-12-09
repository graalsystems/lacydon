#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# smoke.sh — spark-py, sous contrainte PSA restricted simulée.
#
#   runtime-images/spark-py/smoke.sh [image]      (défaut : graal-rt-test/spark-py:3.5.9)
#
# Jamais de --user : on prouve l'identité PAR DÉFAUT (10001). Toujours
# --cap-drop=ALL --security-opt=no-new-privileges. Le spark-submit tourne en
# --read-only avec des tmpfs sur HOME, /tmp et /workspace (emptyDir du pod, §2.6),
# répertoire courant /workspace.
#
# Ce qui est vérifié : identité, tini en PID 1 et code de sortie rendu, curl, Java 17 ;
# puis un vrai `spark-submit --master local[2]` (commande du §3.3) qui :
#   1. ÉCRIT une table Iceberg dans un catalogue local (type hadoop, entrepôt sous
#      /tmp) en SQL — CREATE + deux INSERT —, puis une seconde par l'API DataFrameWriterV2 ;
#   2. la RELIT (agrégats, table de métadonnées `snapshots`) ;
#   3. vérifie la version d'Iceberg chargée (1.11.0) et celle de Spark (3.5.9) ;
#   4. charge S3AFileSystem (hadoop-aws + SDK sur le classpath ; pas de vrai bucket) ;
#   5. fait un toPandas() (Arrow).
#
# Dépendances hôte : docker.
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
expect() { if [ "$2" = "$3" ]; then pass "$1 = $3"; else ko "$1 : attendu [$2], obtenu [$3]"; fi; }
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
par_groupe = {r["grp"]: r["s"] for r in
              spark.sql("SELECT grp, sum(id) AS s FROM local.smoke.t GROUP BY grp").collect()}
snaps = spark.sql("SELECT count(*) FROM local.smoke.t.snapshots").first()[0]
fmt = [r for r in spark.sql("SHOW TBLPROPERTIES local.smoke.t").collect() if r[0] == "format-version"]
print(f"RESULT lignes={n}")
print(f"RESULT somme={s}")
print(f"RESULT groupes={par_groupe['a']},{par_groupe['b']}")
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

# 1. Identité, PID 1, code de sortie, curl, Java --------------------------------
expect "id -u (défaut)" 10001 "$(run "$IMAGE" id -u)"
expect "id -g (défaut)" 10001 "$(run "$IMAGE" id -g)"
expect "PID 1" tini "$(run "$IMAGE" cat /proc/1/comm)"
# tini -> /opt/entrypoint.sh (amont, mode passe-plat) -> la commande, enfant de tini.
expect "commande enfant direct de tini" 1 "$(run "$IMAGE" sh -c 'awk "/^PPid:/ { print \$2 }" /proc/$$/status')"
set +e; run "$IMAGE" sh -c 'exit 5'; rc=$?; set -e
expect "code de sortie rendu par tini" 5 "$rc"
v="$(run "$IMAGE" curl --version | head -1 | cut -d' ' -f2)"
if [ -n "$v" ]; then pass "curl présent ($v)"; else ko "curl absent"; fi
expect "Java (majeure)" 17 "$(run "$IMAGE" sh -c 'java -version 2>&1 | head -1' | sed -E 's/.*"([0-9]+)\..*/\1/')"
expect "/ non inscriptible (rootfs RW)" refuse \
  "$(run "$IMAGE" sh -c 'touch /x 2>/dev/null && echo ecrit || echo refuse')"
expect "jars de /opt/spark non inscriptibles" refuse \
  "$(run "$IMAGE" sh -c 'touch /opt/spark/jars/x 2>/dev/null && echo ecrit || echo refuse')"
# Pilote JDBC PostgreSQL des connecteurs SQL low-code (2026-10-02) : présent, et la JVM le charge.
expect "pilote JDBC PostgreSQL présent" 1 "$(run "$IMAGE" sh -c 'ls /opt/spark/jars | grep -c "^postgresql-42\.7\.13\.jar$"')"
# Client Hive 3.1.3 isolé (métastore Hive 4.x) : 24 jars lisibles, liens vers /opt/spark/jars résolus, hors du classpath.
expect "client Hive 3.1 : jars lisibles" 24 "$(run "$IMAGE" sh -c 'n=0; for f in /opt/graal/hive-3.1/*.jar; do [ -r "$f" ] && n=$((n+1)); done; echo $n')"
expect "client Hive 3.1 : hors du classpath de Spark" 0 "$(run "$IMAGE" sh -c 'ls /opt/spark/jars | grep -c -E "^(hive-(exec|common|serde|shims|standalone-metastore).*-3\.1\.3|calcite-core).*\.jar$"')"
expect "org.postgresql.Driver chargeable" ok \
  "$(run "$IMAGE" sh -c 'unzip -l /opt/spark/jars/postgresql-42.7.13.jar org/postgresql/Driver.class >/dev/null 2>&1 && echo ok || (jar tf /opt/spark/jars/postgresql-42.7.13.jar 2>/dev/null | grep -qx org/postgresql/Driver.class && echo ok) || echo absent')"

# 2. spark-submit local, Iceberg écrit puis relu, rootfs figé -------------------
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
expect "version Spark" 3.5.9 "$(get spark)"
expect "version Iceberg chargée" 1.11.0 "$(get iceberg)"
expect "iceberg : lignes relues" 4 "$(get lignes)"
expect "iceberg : somme" 10 "$(get somme)"
expect "iceberg : sommes par groupe a,b" "4,6" "$(get groupes)"
expect "iceberg : snapshots (2 INSERT)" 2 "$(get snapshots)"
expect "iceberg : table DataFrameWriterV2 relue (m=3)" 143 "$(get t2_m3)"
expect "S3AFileSystem chargée" org.apache.hadoop.fs.s3a.S3AFileSystem "$(get s3a)"
expect "toPandas()" "1,2,3,4" "$(get pandas)"
f="$(get format)"
if [ -n "$f" ]; then pass "format-version de la table = $f"; else ko "format-version illisible"; fi

# 3. Lignage : l'auditeur OpenLineage (ADR 0105, lot H9), transport file, comme lineage.spark.sh.ftl ----------
expect "jar openlineage-spark présent" 1 "$(run "$IMAGE" sh -c 'ls /opt/spark/jars | grep -c "^openlineage-spark_2\.12-1\.54\.0\.jar$"')"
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
if [ "${c:-0}" -ge 1 ]; then pass "OpenLineage : $c événement(s) COMPLETE écrits (transport file)"; else ko "OpenLineage : aucun COMPLETE"; fi
if [ "${o:-0}" -ge 1 ]; then pass "OpenLineage : $o COMPLETE avec des sorties (écriture Iceberg)"; else ko "OpenLineage : aucune sortie"; fi

echo
if [ "$fail" -eq 0 ]; then echo "SMOKE OK  $IMAGE"; else echo "SMOKE KO  $IMAGE"; fi
exit "$fail"
