#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# compat.sh — banc de compatibilité du pont YARN (ADR 0105, lot H12) : des clients Hadoop de plusieurs versions
# (jars de Maven Central, résolus par Maven) jouent contre le pont compilé depuis src/ (Hadoop 3.4.3), un faux
# graal-api local et un stockage S3 jetable (SeaweedFS, image épinglée de dev/compose.yaml). Rien ne sort de la
# machine hormis la résolution Maven et le tirage de l'image.
#
#   runtime-images/yarn-bridge/compat/compat.sh [versions…]      (défaut : 3.1.1 3.3.6 3.4.3)
#   COMPAT_SPARK=0 …                                             (sans la soumission Spark)
#   COMPAT_KEEP=1 …                                              (garde le dossier de travail, pour lire les journaux)
#   compat.sh 3.1.1@/usr/lib/jvm/java-8-openjdk-amd64 …         (un client sur un autre JDK, 8 ou plus)
#   COMPAT_SPARK24_JAVA=<JAVA_HOME d'un JDK 8> …                 (plus une soumission Spark 2.4.8, jars Hadoop 3.1.1)
#
# Par version de client : (1) le protocole du RM émulé (CompatProbe : négociation SASL TOKEN, soumission, rapport,
# liste, application inconnue, arrêt, refus sans jeton) ; (2) un `yarn jar … wordcount` de bout en bout — staging
# et sortie en s3a://, l'application EXÉCUTÉE par le faux graal-api comme dans le pod d'un run (LocalReplay), le
# client conclut par l'historique émulé, sortie relue et comparée ; (3) `mapred job -status` du job (chemin
# Cluster.getJob → historique) et d'un job inconnu ; (4) ViewFS (ViewFileSystemOverloadScheme, Hadoop ≥ 3.3) : un
# wordcount qui lit hdfs://nn/data, monté sur s3a://, sans aucun namenode. Puis (5) une soumission Spark 3.5 en mode
# cluster (soumission seule : le faux graal-api l'accepte comme un pont `mode=distributed`, rien n'est exécuté).
#
# Exige : mvn, docker, curl, python3, un JDK 17 à 21 (`JAVA`, défaut `java` : l'UGI des clients Hadoop < 3.4 casse sur
# un JDK 24 ou plus, Subject.getSubject). Le JDK qui COMPILE peut être plus récent (`JAVAC`). Les clés S3 du banc sont
# tirées au lancement et ne sont écrites que dans le dossier de travail temporaire, effacé à la sortie.
# Sortie : une ligne OK/KO/NA par contrôle et par version, puis la matrice ; code 1 si un contrôle échoue.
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
  if [ -n "${COMPAT_KEEP:-}" ]; then echo "dossier de travail gardé : $WORK (clés S3 du banc dedans : à effacer)"; else rm -rf "$WORK"; fi
}
trap cleanup EXIT

classpath() {  # $1 : répertoire, $2…: dépendances groupId:artifactId:version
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
check() {  # $1 version, $2 contrôle, $3 OK|KO|NA, $4 détail
  printf '%s %-28s %s\n' "$3" "[$1] $2" "${4:-}"
  RESULT["$1|$2"]="$3"
  if [ "$3" = KO ]; then status=1; fi
}

echo "== stockage S3 jetable ($STORE_IMAGE)"
printf '{"identities":[{"name":"compat","credentials":[{"accessKey":"%s","secretKey":"%s"}],"actions":["Admin","Read","Write","List","Tagging"]}]}\n' \
  "$S3_AK" "$S3_SK" > "$WORK/s3.json"
chmod 0644 "$WORK/s3.json"
# Port PUBLIÉ sur la boucle locale, jamais l'IP du conteneur : sous Docker Desktop (WSL), l'IP d'un conteneur
# n'est pas routée depuis l'hôte, et chaque curl attendait sans fin (mesuré le 2026-11-05, 172.17.0.2:8333).
# Pont, clients et faux graal-api tournent tous sur l'hôte : 127.0.0.1 sert les deux moteurs.
docker run -d --rm --name "$STORE" -p 127.0.0.1::8333 -v "$WORK/s3.json:/etc/graal-s3.json:ro" "$STORE_IMAGE" \
  server -ip.bind=0.0.0.0 -s3 -s3.port=8333 -s3.config=/etc/graal-s3.json >/dev/null
S3_PORT="$(docker port "$STORE" 8333/tcp | head -n 1 | sed 's/.*://')"
[ -n "$S3_PORT" ] || { echo "port S3 du conteneur $STORE non publié"; exit 1; }
S3_ENDPOINT="http://127.0.0.1:$S3_PORT"
for _ in $(seq 1 60); do curl -sf --max-time 2 -o /dev/null "$S3_ENDPOINT/healthz" && break; sleep 1; done
for _ in $(seq 1 30); do
  docker exec "$STORE" sh -c "echo 's3.bucket.create -name $BUCKET' | weed shell" >/dev/null 2>&1 \
    && docker exec "$STORE" sh -c "echo 's3.bucket.list' | weed shell" 2>/dev/null | grep -q "$BUCKET" && break
  sleep 2
done
docker exec "$STORE" sh -c "echo 's3.bucket.list' | weed shell" 2>/dev/null | grep -q "$BUCKET" \
  || { echo "seau $BUCKET non créé"; exit 1; }
echo "   $S3_ENDPOINT, seau $BUCKET"
export AWS_ACCESS_KEY_ID="$S3_AK" AWS_SECRET_ACCESS_KEY="$S3_SK" AWS_DEFAULT_REGION=us-east-1

echo "== pont YARN (src/, Hadoop 3.4.3) et côté run (LocalReplay, hadoop-aws 3.4.3)"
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
for _ in $(seq 1 60); do grep -q "sur 127.0.0.1:$RM_PORT" "$WORK/bridge.log" 2>/dev/null && break; sleep 1; done
grep -q "sur 127.0.0.1:$RM_PORT" "$WORK/bridge.log" || { echo "le pont n'a pas démarré"; tail -20 "$WORK/bridge.log"; exit 1; }
GRAAL_YARN_TOKEN_KEY="$KEY" GRAAL_YARN_HISTORY_PORT="$HIST_PORT" "$JAVA" -cp "$WORK/bridge/classes:$BRIDGE_CP" \
  graal.systems.yarn.TokenTool "$WORK/graal-yarn.tokens" "127.0.0.1:$RM_PORT" compat bridge-1 project-1 identity-1 3600 >/dev/null
export HADOOP_TOKEN_FILE_LOCATION="$WORK/graal-yarn.tokens" HADOOP_USER_NAME=compat

# La configuration du client, rendue comme YarnClientConfig (backend) : seau du pont en fs.defaultFS, adresses du RM et
# de l'historique, staging relatif au seau, am-access-disabled. $1 : dossier, $2… : propriétés core-site en plus.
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
  # La progression et la conclusion du client (« Job … completed successfully », compteurs) passent par log4j.
  printf '%s\n' 'log4j.rootLogger=WARN, console' 'log4j.logger.org.apache.hadoop.mapreduce.Job=INFO' \
    'log4j.logger.org.apache.hadoop.mapred.JobClient=INFO' 'log4j.logger.org.apache.spark.deploy.yarn.Client=INFO' \
    'log4j.appender.console=org.apache.log4j.ConsoleAppender' 'log4j.appender.console.target=System.err' \
    'log4j.appender.console.layout=org.apache.log4j.PatternLayout' 'log4j.appender.console.layout.ConversionPattern=%p %c{1}: %m%n' \
    > "$dir/log4j.properties"
}

# Hadoop 3.1 lit le résolveur DNS interne du JDK (SecurityUtil$QualifiedHostResolver) : export explicite sur JDK 17+.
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

# wordcount de bout en bout ; $1 version, $2 nom du contrôle, $3 conf, $4 entrée, $5 sortie
wordcount() {
  local v="$1" name="$2" conf="$3" in="$4" out="$5" slug
  slug="$(tr -c 'A-Za-z0-9\n' '-' <<< "$2")"
  local log="$WORK/client-$1/$slug.log"
  # Code de sortie de l'exemple = waitForCompletion (le client 3.1 journalise par slf4j sans liaison : rien ne s'affiche).
  if "$JAVA" "${JVM_OPENS[@]}" -cp "$conf:$CP" org.apache.hadoop.util.RunJar "$EXAMPLES" wordcount "$in" "$out" > "$log" 2>&1; then
    local job; job="$(grep -o 'job_[0-9]*_[0-9]*' "$log" | head -1 || true)"
    if [ -z "$job" ]; then  # l'identifiant de la dernière soumission avec ressources, vue par le faux graal-api
      job="$(grep 'ressources=[1-9]' "$WORK/api.log" | tail -1 | grep -o 'application_[0-9]*_[0-9]*' | sed 's/^application_/job_/' || true)"
    fi
    "$JAVA" "${JVM_OPENS[@]}" -cp "$conf:$CP" org.apache.hadoop.fs.FsShell -cat "$out/part-r-*" 2>/dev/null | sort > "$WORK/client-$v/$slug.out"
    if cmp -s "$WORK/client-$v/$slug.out" "$WORK/expected.txt"; then
      check "$v" "$name" OK "$job, $(grep -m1 -o 'Map input records=[0-9]*' "$log" || echo 'compteurs non journalisés'), sortie relue = attendue"
    else
      check "$v" "$name" KO "$job : sortie différente de l'attendue"; diff "$WORK/expected.txt" "$WORK/client-$v/$slug.out" | head -5 || true
    fi
    LAST_JOB="$job"
  else
    check "$v" "$name" KO "voir ci-dessous"; grep -v -E '^\s+at |^Picked up|^SLF4J' "$log" | grep -E "Exception|ERROR|Error|Caused" | head -8 || true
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
    check "$v" "protocole RM" OK "$(grep -c '^OK' "$WORK/client-$v/probe.log") contrôles"
  else
    check "$v" "protocole RM" KO "$(grep '^KO' "$WORK/client-$v/probe.log" | tr '\n' ' ')"; tail -5 "$WORK/client-$v/stderr.log"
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
      check "$v" "historique (job -status)" OK "$LAST_JOB SUCCEEDED, $(grep -c '=' "$WORK/client-$v/status.log") compteurs"
    else
      check "$v" "historique (job -status)" KO "$(grep -E 'state|Exception' "$WORK/client-$v/status.log" | head -2 | tr '\n' ' ')"
    fi
  else
    check "$v" "historique (job -status)" KO "pas de job à relire"
  fi
  if "$JAVA" "${JVM_OPENS[@]}" -cp "$WORK/client-$v/conf:$CP" org.apache.hadoop.mapred.JobClient -status job_1_9999 \
       > "$WORK/client-$v/unknown.log" 2>&1; then
    check "$v" "historique (job inconnu)" KO "aucune erreur"
  else
    check "$v" "historique (job inconnu)" OK "$(grep -m1 -o -E 'Could not find job[^.]*|ApplicationNotFound[A-Za-z]*' "$WORK/client-$v/unknown.log" || echo refusé)"
  fi

  if "$JAVA" -cp "$CP" org.apache.hadoop.util.VersionInfo 2>/dev/null | head -1 | grep -qE 'Hadoop 3\.[3-9]'; then
    client_conf "$WORK/client-$v/conf-viewfs" fs.hdfs.impl org.apache.hadoop.fs.viewfs.ViewFileSystemOverloadScheme \
      fs.viewfs.mounttable.nn.link./data "s3a://$BUCKET/hdfs/data"
    "$JAVA" "${JVM_OPENS[@]}" -cp "$WORK/client-$v/conf:$CP" org.apache.hadoop.fs.FsShell -put -f "$WORK/words.txt" \
      "s3a://$BUCKET/hdfs/data/$v/in/words.txt" > "$WORK/client-$v/put-viewfs.log" 2>&1 || true
    wordcount "$v" "ViewFS hdfs:// → s3a://" "$WORK/client-$v/conf-viewfs" "hdfs://nn/data/$v/in" "s3a://$BUCKET/compat/$v/out-viewfs"
  else
    check "$v" "ViewFS hdfs:// → s3a://" NA "ViewFileSystemOverloadScheme absent de hadoop-common $hv"
  fi
done
JAVA="$JAVA_SERVER"; JVM_OPENS=("${SERVER_OPENS[@]}")

if [ "${COMPAT_SPARK:-1}" != 0 ]; then
  echo "== client Spark $SPARK_VERSION (Hadoop $SPARK_HADOOP), mode cluster, soumission seule"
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
    check "spark-$SPARK_VERSION" "soumission mode cluster" OK "$(grep -m1 'type=SPARK' "$WORK/api.log" | cut -d' ' -f3-6)"
  else
    check "spark-$SPARK_VERSION" "soumission mode cluster" KO "voir ci-dessous"; grep -E "Exception|ERROR" "$WORK/spark/submit.log" | head -8
  fi
fi

if [ -n "${COMPAT_SPARK24_JAVA:-}" ]; then
  echo "== client Spark 2.4.8 (jars Hadoop 3.1.1, JDK 8), mode cluster, soumission seule"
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
    check "spark-2.4.8" "soumission mode cluster" OK "$(grep 'type=SPARK' "$WORK/api.log" | tail -1 | cut -d' ' -f3-8)"
  else
    check "spark-2.4.8" "soumission mode cluster" KO "voir ci-dessous"
    grep -v -E '^\s+at |^Picked up' "$WORK/spark24/submit.log" | grep -E "Exception|ERROR|Error|Caused" | head -8 || true
  fi
fi

echo "== matrice (pont Hadoop 3.4.3, stockage $STORE_IMAGE, JDK $("$JAVA" -version 2>&1 | grep -m1 version | cut -d'"' -f2))"
for k in "${!RESULT[@]}"; do printf '%-4s %s\n' "${RESULT[$k]}" "${k/|/ — }"; done | sort -k2
echo "== appels reçus par le faux graal-api"
grep -v "^API run" "$WORK/api.log" | sed -E 's/application_[0-9]+_[0-9]+/application_…/g' | sort | uniq -c
grep "^API run" "$WORK/api.log" || true
exit $status
