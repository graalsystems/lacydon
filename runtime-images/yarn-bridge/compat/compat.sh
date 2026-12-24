#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# compat.sh — compatibility bench of the YARN bridge (ADR 0105, lot H12): Hadoop clients of several versions
# (Maven Central jars, resolved by Maven) play against the bridge compiled from src/ (Hadoop 3.4.3), a local fake
# graal-api and a throwaway S3 storage (SeaweedFS, image pinned from dev/compose.yaml). Nothing leaves the
# machine apart from the Maven resolution and the image pull.
#
#   runtime-images/yarn-bridge/compat/compat.sh [versions…]      (default: 3.1.1 3.3.6 3.4.3)
#   COMPAT_SPARK=0 …                                             (without the Spark submission)
#   COMPAT_KEEP=1 …                                              (keeps the working directory, to read the logs)
#   compat.sh 3.1.1@/usr/lib/jvm/java-8-openjdk-amd64 …         (a client on another JDK, 8 or later)
#   COMPAT_SPARK24_JAVA=<JAVA_HOME of a JDK 8> …                 (plus a Spark 2.4.8 submission, Hadoop 3.1.1 jars)
#
# Per client version: (1) the protocol of the emulated RM (CompatProbe: SASL TOKEN negotiation, submission, report,
# list, unknown application, kill, refusal without a token); (2) an end-to-end `yarn jar … wordcount` — staging
# and output in s3a://, the application EXECUTED by the fake graal-api as in a run pod (LocalReplay), the
# client concludes through the emulated history, output read back and compared; (3) `mapred job -status` of the job (path
# Cluster.getJob → history) and of an unknown job; (4) ViewFS (ViewFileSystemOverloadScheme, Hadoop ≥ 3.3): a
# wordcount that reads hdfs://nn/data, mounted on s3a://, without any namenode. Then (5) a Spark 3.5 submission in cluster
# mode (submission only: the fake graal-api accepts it like a `mode=distributed` bridge, nothing is executed).
#
# Requires: mvn, docker, curl, python3, a JDK 17 to 21 (`JAVA`, default `java`: the UGI of Hadoop clients < 3.4 breaks on
# a JDK 24 or later, Subject.getSubject). The JDK that COMPILES can be newer (`JAVAC`). The bench S3 keys are
# drawn at launch and only written in the temporary working directory, deleted on exit.
# Output: one OK/KO/NA line per check and per version, then the matrix; code 1 if a check fails.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SRC="$HERE/../src"
if [ $# -gt 0 ]; then VERSIONS=("$@"); else VERSIONS=(3.1.1 3.3.6 3.4.3); fi
JAVA="${JAVA:-java}"
JAVAC="${JAVAC:-javac}"
STORE_IMAGE="${COMPAT_STORE_IMAGE:-chrislusf/seaweedfs:4.47}"
SPARK_VERSION="${COMPAT_SPARK_VERSION:-3.5.3}"
SPARK_HADOOP="${COMPAT_SPARK_HADOOP:-3.3.4}"
BUCKET=graal-compat
WORK="$(mktemp -d "${TMPDIR:-/tmp}/graal-yarn-compat.XXXXXX")"
KEY="$(head -c 48 /dev/urandom | base64 | tr -d '/+=' | head -c 48)"
S3_AK="compat$(head -c 8 /dev/urandom | od -An -tx1 | tr -d ' \n')"
S3_SK="$(head -c 30 /dev/urandom | base64 | tr -d '/+=' | head -c 40)"
STORE="graal-compat-s3-$$"
pids=()
cleanup() {
  for p in "${pids[@]}"; do kill "$p" 2>/dev/null || true; done
  docker rm -f "$STORE" >/dev/null 2>&1 || true
  if [ -n "${COMPAT_KEEP:-}" ]; then echo "working directory kept: $WORK (bench S3 keys inside: delete them)"; else rm -rf "$WORK"; fi
}
trap cleanup EXIT

classpath() {  # $1: directory, $2…: groupId:artifactId:version dependencies
  local dir="$1"; shift
  mkdir -p "$dir"
  {
    printf '<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion>'
    printf '<groupId>graal.compat</groupId><artifactId>cp</artifactId><version>1</version><packaging>pom</packaging><dependencies>'
    for d in "$@"; do
      IFS=: read -r g a v <<< "$d"
      printf '<dependency><groupId>%s</groupId><artifactId>%s</artifactId><version>%s</version></dependency>' "$g" "$a" "$v"
    done
    printf '</dependencies></project>'
  } > "$dir/pom.xml"
  (cd "$dir" && mvn -q -B org.apache.maven.plugins:maven-dependency-plugin:3.7.0:build-classpath -Dmdep.outputFile=cp.txt >/dev/null)
  cat "$dir/cp.txt"
}

free_port() { python3 -c 'import socket; s=socket.socket(); s.bind(("127.0.0.1",0)); print(s.getsockname()[1]); s.close()'; }
property() { printf '  <property><name>%s</name><value>%s</value></property>\n' "$1" "$2"; }
site() { { printf '<?xml version="1.0"?>\n<configuration>\n'; cat; printf '</configuration>\n'; } > "$1"; }

declare -A RESULT
status=0
check() {  # $1 version, $2 check, $3 OK|KO|NA, $4 detail
  printf '%s %-28s %s\n' "$3" "[$1] $2" "${4:-}"
  RESULT["$1|$2"]="$3"
  if [ "$3" = KO ]; then status=1; fi
}

echo "== disposable S3 storage ($STORE_IMAGE)"
printf '{"identities":[{"name":"compat","credentials":[{"accessKey":"%s","secretKey":"%s"}],"actions":["Admin","Read","Write","List","Tagging"]}]}\n' \
  "$S3_AK" "$S3_SK" > "$WORK/s3.json"
chmod 0644 "$WORK/s3.json"
# Port PUBLISHED on loopback, never the container IP: under Docker Desktop (WSL), a container IP
# is not routed from the host, and every curl waited forever (measured on 2026-11-05, 172.17.0.2:8333).
# Bridge, clients and fake graal-api all run on the host: 127.0.0.1 serves both engines.
docker run -d --rm --name "$STORE" -p 127.0.0.1::8333 -v "$WORK/s3.json:/etc/graal-s3.json:ro" "$STORE_IMAGE" \
  server -ip.bind=0.0.0.0 -s3 -s3.port=8333 -s3.config=/etc/graal-s3.json >/dev/null
S3_PORT="$(docker port "$STORE" 8333/tcp | head -n 1 | sed 's/.*://')"
[ -n "$S3_PORT" ] || { echo "S3 port of container $STORE not published"; exit 1; }
S3_ENDPOINT="http://127.0.0.1:$S3_PORT"
for _ in $(seq 1 60); do curl -sf --max-time 2 -o /dev/null "$S3_ENDPOINT/healthz" && break; sleep 1; done
for _ in $(seq 1 30); do
  docker exec "$STORE" sh -c "echo 's3.bucket.create -name $BUCKET' | weed shell" >/dev/null 2>&1 \
    && docker exec "$STORE" sh -c "echo 's3.bucket.list' | weed shell" 2>/dev/null | grep -q "$BUCKET" && break
  sleep 2
done
docker exec "$STORE" sh -c "echo 's3.bucket.list' | weed shell" 2>/dev/null | grep -q "$BUCKET" \
  || { echo "bucket $BUCKET not created"; exit 1; }
echo "   $S3_ENDPOINT, seau $BUCKET"
export AWS_ACCESS_KEY_ID="$S3_AK" AWS_SECRET_ACCESS_KEY="$S3_SK" AWS_DEFAULT_REGION=us-east-1

echo "== YARN bridge (src/, Hadoop 3.4.3) and run side (LocalReplay, hadoop-aws 3.4.3)"
H=org.apache.hadoop
BRIDGE_CP="$(classpath "$WORK/bridge" $H:hadoop-common:3.4.3 $H:hadoop-yarn-client:3.4.3 $H:hadoop-mapreduce-client-core:3.4.3 \
  $H:hadoop-mapreduce-client-common:3.4.3 $H:hadoop-mapreduce-client-shuffle:3.4.3 $H:hadoop-hdfs-client:3.4.3 $H:hadoop-aws:3.4.3)"
mkdir -p "$WORK/bridge/classes"
"$JAVAC" --release 11 -nowarn -encoding UTF-8 -cp "$BRIDGE_CP" -d "$WORK/bridge/classes" $(find "$SRC" -name '*.java' | sort)

API_PORT="$(free_port)"; RM_PORT="$(free_port)"; HIST_PORT="$(free_port)"; SCHED_PORT="$(free_port)"; NODES_PORT="$(free_port)"
GRAAL_COMPAT_JAVA="$JAVA" GRAAL_COMPAT_REPLAY_CP="$WORK/bridge/classes:$BRIDGE_CP" GRAAL_COMPAT_WORK="$WORK" \
  GRAAL_YARN_S3_ENDPOINT="$S3_ENDPOINT" GRAAL_YARN_S3_PATH_STYLE=true \
  python3 "$HERE/fake_graal_api.py" "$API_PORT" > "$WORK/api.log" 2>&1 & pids+=($!)
GRAAL_YARN_TOKEN_KEY="$KEY" GRAAL_API_INTERNAL_URL="http://127.0.0.1:$API_PORT" GRAAL_YARN_BRIDGE_BIND=127.0.0.1 \
  GRAAL_YARN_BRIDGE_PORT="$RM_PORT" GRAAL_YARN_HISTORY_PORT="$HIST_PORT" GRAAL_YARN_SCHEDULER_PORT="$SCHED_PORT" \
  GRAAL_YARN_NODES_PORT="$NODES_PORT" \
  "$JAVA" -cp "$WORK/bridge/classes:$BRIDGE_CP" graal.systems.yarn.Bridge > "$WORK/bridge.log" 2>&1 & pids+=($!)
for _ in $(seq 1 60); do grep -q "listening on 127.0.0.1:$RM_PORT" "$WORK/bridge.log" 2>/dev/null && break; sleep 1; done
grep -q "listening on 127.0.0.1:$RM_PORT" "$WORK/bridge.log" || { echo "the bridge did not start"; tail -20 "$WORK/bridge.log"; exit 1; }
GRAAL_YARN_TOKEN_KEY="$KEY" GRAAL_YARN_HISTORY_PORT="$HIST_PORT" "$JAVA" -cp "$WORK/bridge/classes:$BRIDGE_CP" \
  graal.systems.yarn.TokenTool "$WORK/graal-yarn.tokens" "127.0.0.1:$RM_PORT" compat bridge-1 project-1 identity-1 3600 >/dev/null
export HADOOP_TOKEN_FILE_LOCATION="$WORK/graal-yarn.tokens" HADOOP_USER_NAME=compat

# The client configuration, rendered like YarnClientConfig (backend): bridge bucket as fs.defaultFS, RM and history
# addresses, staging relative to the bucket, am-access-disabled. $1: directory, $2…: extra core-site properties.
client_conf() {
  local dir="$1"; shift
  mkdir -p "$dir"
  { property fs.defaultFS "s3a://$BUCKET"; property fs.s3a.endpoint "$S3_ENDPOINT"
    property fs.s3a.connection.ssl.enabled false; property fs.s3a.path.style.access true
    property fs.s3a.endpoint.region us-east-1; property hadoop.security.token.service.use_ip false
    while [ $# -gt 1 ]; do property "$1" "$2"; shift 2; done; } | site "$dir/core-site.xml"
  { property yarn.resourcemanager.address "127.0.0.1:$RM_PORT"; property yarn.resourcemanager.scheduler.address "127.0.0.1:$SCHED_PORT"
    property yarn.resourcemanager.connect.max-wait.ms 15000; property yarn.resourcemanager.connect.retry-interval.ms 1000; } \
    | site "$dir/yarn-site.xml"
  { property mapreduce.framework.name yarn; property mapreduce.jobhistory.address "127.0.0.1:$HIST_PORT"
    property yarn.app.mapreduce.am.staging-dir /tmp/hadoop-yarn/staging; property mapreduce.job.am-access-disabled true
    property mapreduce.client.completion.pollinterval 1000; } | site "$dir/mapred-site.xml"
  # The client’s progress and conclusion ("Job … completed successfully", counters) go through log4j.
  printf '%s\n' 'log4j.rootLogger=WARN, console' 'log4j.logger.org.apache.hadoop.mapreduce.Job=INFO' \
    'log4j.logger.org.apache.hadoop.mapred.JobClient=INFO' 'log4j.logger.org.apache.spark.deploy.yarn.Client=INFO' \
    'log4j.appender.console=org.apache.log4j.ConsoleAppender' 'log4j.appender.console.target=System.err' \
    'log4j.appender.console.layout=org.apache.log4j.PatternLayout' 'log4j.appender.console.layout.ConversionPattern=%p %c{1}: %m%n' \
    > "$dir/log4j.properties"
}

# Hadoop 3.1 reads the JDK’s internal DNS resolver (SecurityUtil$QualifiedHostResolver): explicit export on JDK 17+.
JVM_OPENS=(--add-opens java.base/java.lang=ALL-UNNAMED --add-opens java.base/java.nio=ALL-UNNAMED --add-opens java.base/sun.nio.ch=ALL-UNNAMED
           --add-exports java.base/sun.net.dns=ALL-UNNAMED --add-exports java.base/sun.net.util=ALL-UNNAMED)
python3 - "$WORK/words.txt" "$WORK/expected.txt" <<'PY'
import sys, collections
words = ["graal", "hadoop", "yarn", "iceberg", "spark", "s3a"]
lines = [" ".join(words[(i * 7 + j) % len(words)] for j in range(i % 5 + 1)) for i in range(400)]
open(sys.argv[1], "w").write("\n".join(lines) + "\n")
counts = collections.Counter(w for l in lines for w in l.split())
open(sys.argv[2], "w").write("".join("%s\t%d\n" % (w, counts[w]) for w in sorted(counts)))
PY

# end-to-end wordcount; $1 version, $2 name of the check, $3 conf, $4 input, $5 output
wordcount() {
  local v="$1" name="$2" conf="$3" in="$4" out="$5" slug
  slug="$(tr -c 'A-Za-z0-9\n' '-' <<< "$2")"
  local log="$WORK/client-$1/$slug.log"
  # Exit code of the example = waitForCompletion (the 3.1 client logs through slf4j without a binding: nothing is printed).
  if "$JAVA" "${JVM_OPENS[@]}" -cp "$conf:$CP" org.apache.hadoop.util.RunJar "$EXAMPLES" wordcount "$in" "$out" > "$log" 2>&1; then
    local job; job="$(grep -o 'job_[0-9]*_[0-9]*' "$log" | head -1 || true)"
    if [ -z "$job" ]; then  # the identifier of the last submission with resources, seen by the fake graal-api
      job="$(grep 'resources=[1-9]' "$WORK/api.log" | tail -1 | grep -o 'application_[0-9]*_[0-9]*' | sed 's/^application_/job_/' || true)"
    fi
    "$JAVA" "${JVM_OPENS[@]}" -cp "$conf:$CP" org.apache.hadoop.fs.FsShell -cat "$out/part-r-*" 2>/dev/null | sort > "$WORK/client-$v/$slug.out"
    if cmp -s "$WORK/client-$v/$slug.out" "$WORK/expected.txt"; then
      check "$v" "$name" OK "$job, $(grep -m1 -o 'Map input records=[0-9]*' "$log" || echo 'counters not logged'), output read back = expected"
    else
      check "$v" "$name" KO "$job: output differs from the expected one"; diff "$WORK/expected.txt" "$WORK/client-$v/$slug.out" | head -5 || true
    fi
    LAST_JOB="$job"
  else
    check "$v" "$name" KO "see below"; grep -v -E '^\s+at |^Picked up|^SLF4J' "$log" | grep -E "Exception|ERROR|Error|Caused" | head -8 || true
    LAST_JOB=""
  fi
}

JAVA_SERVER="$JAVA"
SERVER_OPENS=("${JVM_OPENS[@]}")
for spec in "${VERSIONS[@]}"; do
  hv="${spec%%@*}"
  JAVA="$JAVA_SERVER"; JVM_OPENS=("${SERVER_OPENS[@]}")
  if [ "$spec" != "$hv" ]; then JAVA="${spec#*@}/bin/java"; fi
  major="$("$JAVA" -version 2>&1 | grep -m1 version | cut -d'"' -f2 | sed -E 's/^1\.//' | cut -d. -f1)"
  release=11
  if [ "$major" = 8 ]; then release=8; JVM_OPENS=(); fi
  v="$hv"; if [ "$spec" != "$hv" ]; then v="$hv-jdk$major"; fi
  echo "== client Hadoop $hv (JDK $major)"
  CP="$(classpath "$WORK/client-$v" $H:hadoop-client:"$hv" $H:hadoop-aws:"$hv" $H:hadoop-mapreduce-examples:"$hv")"
  EXAMPLES="$(tr ':' '\n' <<< "$CP" | grep "hadoop-mapreduce-examples-$hv.jar")"
  mkdir -p "$WORK/client-$v/classes"
  "$JAVAC" --release "$release" -nowarn -encoding UTF-8 -cp "$CP" -d "$WORK/client-$v/classes" "$HERE/CompatProbe.java"
  if "$JAVA" "${JVM_OPENS[@]}" -cp "$WORK/client-$v/classes:$CP" CompatProbe "127.0.0.1:$RM_PORT" \
       "$WORK/graal-yarn.tokens" 2>"$WORK/client-$v/stderr.log" > "$WORK/client-$v/probe.log"; then
    check "$v" "RM protocol" OK "$(grep -c '^OK' "$WORK/client-$v/probe.log") checks"
  else
    check "$v" "protocol RM" KO "$(grep '^KO' "$WORK/client-$v/probe.log" | tr '\n' ' ')"; tail -5 "$WORK/client-$v/stderr.log"
  fi

  client_conf "$WORK/client-$v/conf"
  "$JAVA" "${JVM_OPENS[@]}" -cp "$WORK/client-$v/conf:$CP" org.apache.hadoop.fs.FsShell -mkdir -p "s3a://$BUCKET/compat/$v/in" \
    "s3a://$BUCKET/hdfs/data/$v/in" > "$WORK/client-$v/mkdir.log" 2>&1 || tail -3 "$WORK/client-$v/mkdir.log"
  "$JAVA" "${JVM_OPENS[@]}" -cp "$WORK/client-$v/conf:$CP" org.apache.hadoop.fs.FsShell -put -f "$WORK/words.txt" \
    "s3a://$BUCKET/compat/$v/in/words.txt" > "$WORK/client-$v/put.log" 2>&1 || { tail -5 "$WORK/client-$v/put.log"; }
  wordcount "$v" "yarn jar wordcount" "$WORK/client-$v/conf" "s3a://$BUCKET/compat/$v/in" "s3a://$BUCKET/compat/$v/out"

  if [ -n "$LAST_JOB" ]; then
    if "$JAVA" "${JVM_OPENS[@]}" -cp "$WORK/client-$v/conf:$CP" org.apache.hadoop.mapred.JobClient -status "$LAST_JOB" \
         > "$WORK/client-$v/status.log" 2>&1 && grep -q "SUCCEEDED" "$WORK/client-$v/status.log"; then
      check "$v" "history (job -status)" OK "$LAST_JOB SUCCEEDED, $(grep -c '=' "$WORK/client-$v/status.log") counters"
    else
      check "$v" "history (job -status)" KO "$(grep -E 'state|Exception' "$WORK/client-$v/status.log" | head -2 | tr '\n' ' ')"
    fi
  else
    check "$v" "history (job -status)" KO "no job to read back"
  fi
  if "$JAVA" "${JVM_OPENS[@]}" -cp "$WORK/client-$v/conf:$CP" org.apache.hadoop.mapred.JobClient -status job_1_9999 \
       > "$WORK/client-$v/unknown.log" 2>&1; then
    check "$v" "history (unknown job)" KO "no error"
  else
    check "$v" "history (unknown job)" OK "$(grep -m1 -o -E 'Could not find job[^.]*|ApplicationNotFound[A-Za-z]*' "$WORK/client-$v/unknown.log" || echo refused)"
  fi

  if "$JAVA" -cp "$CP" org.apache.hadoop.util.VersionInfo 2>/dev/null | head -1 | grep -qE 'Hadoop 3\.[3-9]'; then
    client_conf "$WORK/client-$v/conf-viewfs" fs.hdfs.impl org.apache.hadoop.fs.viewfs.ViewFileSystemOverloadScheme \
      fs.viewfs.mounttable.nn.link./data "s3a://$BUCKET/hdfs/data"
    "$JAVA" "${JVM_OPENS[@]}" -cp "$WORK/client-$v/conf:$CP" org.apache.hadoop.fs.FsShell -put -f "$WORK/words.txt" \
      "s3a://$BUCKET/hdfs/data/$v/in/words.txt" > "$WORK/client-$v/put-viewfs.log" 2>&1 || true
    wordcount "$v" "ViewFS hdfs:// → s3a://" "$WORK/client-$v/conf-viewfs" "hdfs://nn/data/$v/in" "s3a://$BUCKET/compat/$v/out-viewfs"
  else
    check "$v" "ViewFS hdfs:// → s3a://" NA "ViewFileSystemOverloadScheme absent from hadoop-common $hv"
  fi
done
JAVA="$JAVA_SERVER"; JVM_OPENS=("${SERVER_OPENS[@]}")

if [ "${COMPAT_SPARK:-1}" != 0 ]; then
  echo "== Spark $SPARK_VERSION client (Hadoop $SPARK_HADOOP), cluster mode, submission only"
  SPARK_CP="$(classpath "$WORK/spark" org.apache.spark:spark-yarn_2.12:"$SPARK_VERSION" $H:hadoop-aws:"$SPARK_HADOOP")"
  client_conf "$WORK/spark/conf"
  SPARK_OPENS=()
  for m in java.lang java.lang.invoke java.lang.reflect java.io java.net java.nio java.util java.util.concurrent \
           java.util.concurrent.atomic jdk.internal.ref sun.nio.ch sun.nio.cs sun.security.action sun.util.calendar; do
    SPARK_OPENS+=(--add-opens "java.base/$m=ALL-UNNAMED")
  done
  before="$(grep -c 'type=SPARK' "$WORK/api.log" || true)"
  if HADOOP_CONF_DIR="$WORK/spark/conf" "$JAVA" "${SPARK_OPENS[@]}" -cp "$WORK/spark/conf:$SPARK_CP" org.apache.spark.deploy.SparkSubmit \
       --master yarn --deploy-mode cluster --class org.apache.spark.examples.SparkPi \
       --conf spark.yarn.submit.waitAppCompletion=false --conf 'spark.yarn.jars=local:/opt/spark/jars/*' \
       --conf "spark.yarn.stagingDir=s3a://$BUCKET/spark-staging" --conf spark.ui.enabled=false \
       "$EXAMPLES" 10 > "$WORK/spark/submit.log" 2>&1 \
     && [ "$(grep -c 'type=SPARK' "$WORK/api.log" || true)" -gt "$before" ]; then
    check "spark-$SPARK_VERSION" "submission mode cluster" OK "$(grep -m1 'type=SPARK' "$WORK/api.log" | cut -d' ' -f3-6)"
  else
    check "spark-$SPARK_VERSION" "cluster mode submission" KO "see below"; grep -E "Exception|ERROR" "$WORK/spark/submit.log" | head -8
  fi
fi

if [ -n "${COMPAT_SPARK24_JAVA:-}" ]; then
  echo "== Spark 2.4.8 client (Hadoop 3.1.1 jars, JDK 8), cluster mode, submission only"
  SPARK24_CP="$(classpath "$WORK/spark24" org.apache.spark:spark-yarn_2.11:2.4.8 $H:hadoop-client:3.1.1 \
    $H:hadoop-yarn-client:3.1.1 $H:hadoop-yarn-api:3.1.1 $H:hadoop-yarn-common:3.1.1 $H:hadoop-aws:3.1.1 \
    $H:hadoop-mapreduce-examples:3.1.1)"
  EXAMPLES24="$(tr ':' '\n' <<< "$SPARK24_CP" | grep "hadoop-mapreduce-examples-3.1.1.jar")"
  client_conf "$WORK/spark24/conf"
  before="$(grep -c 'type=SPARK' "$WORK/api.log" || true)"
  if HADOOP_CONF_DIR="$WORK/spark24/conf" "$COMPAT_SPARK24_JAVA/bin/java" -cp "$WORK/spark24/conf:$SPARK24_CP" \
       org.apache.spark.deploy.SparkSubmit --master yarn --deploy-mode cluster --class org.apache.spark.examples.SparkPi \
       --conf spark.yarn.submit.waitAppCompletion=false --conf 'spark.yarn.jars=local:/opt/spark/jars/*' \
       --conf "spark.yarn.stagingDir=s3a://$BUCKET/spark-staging" --conf spark.ui.enabled=false \
       "$EXAMPLES24" 10 > "$WORK/spark24/submit.log" 2>&1 \
     && [ "$(grep -c 'type=SPARK' "$WORK/api.log" || true)" -gt "$before" ]; then
    check "spark-2.4.8" "submission mode cluster" OK "$(grep 'type=SPARK' "$WORK/api.log" | tail -1 | cut -d' ' -f3-8)"
  else
    check "spark-2.4.8" "cluster mode submission" KO "see below"
    grep -v -E '^\s+at |^Picked up' "$WORK/spark24/submit.log" | grep -E "Exception|ERROR|Error|Caused" | head -8 || true
  fi
fi

echo "== matrix (Hadoop 3.4.3 bridge, storage $STORE_IMAGE, JDK $("$JAVA" -version 2>&1 | grep -m1 version | cut -d'"' -f2))"
for k in "${!RESULT[@]}"; do printf '%-4s %s\n' "${RESULT[$k]}" "${k/|/ — }"; done | sort -k2
echo "== calls received by the fake graal-api"
grep -v "^API run" "$WORK/api.log" | sed -E 's/application_[0-9]+_[0-9]+/application_…/g' | sort | uniq -c
grep "^API run" "$WORK/api.log" || true
exit $status
