<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%

 ADR 0114, lot K4 (2026-11-25): the run of the TEST of a KERBERIZED connection (hdfs, hive-metastore, kafka).
 graal-api no longer speaks Kerberos: this run carries the connection's ticket like an ordinary run that
 lists it (kinit init container, krb5-renew sidecar, cache and krb5.conf READ-ONLY: _kerberos.ftl) and does
 the MINIMAL operation of the type, on the runtime image that carries its client:

   hdfs            `hadoop` image : hdfs dfs -ls -d <path> on the namenode RPC (getFileInfo), core-site.xml
   from
                                    kerberos.hadoop.sh.ftl (kerberos authentication, namenode principal);
   hive-metastore  `spark` image  : the list of databases through Spark's Hive client (SASL GSSAPI), with
   the conf of
                                    a run (HiveMetastoreConnections.conf: URI, principal, 3.1 client for a
                                    Hive 4);
   kafka           `kafka` image  : the broker metadata (kafka-topics.sh --list) over
   SASL_PLAINTEXT/GSSAPI, the
                                    ticket read from the cache (useTicketCache), no keytab.

 Nothing comes from the job (no debug, no secrets, no code); no secret is read here. Each value of the
 connection is an inert shell word (`shq`). Output: the end of the client's error (GRAAL_* lines removed),
 then ONE line `GRAAL_PROBE {"probe":"kerberos","type","ok","error","count","latency_ms"}` — `error` from a
 CLOSED list (ConnectionTestRuns.KERBEROS_ERRORS), cleaned again by graal-api. A refused ticket never gets
 here: the container does not start, the KERBEROS_* reason of the failed event makes the result. Exit code 0.
-->
set -u
umask 077
graal_probe_dir="${r"${TMPDIR:-/tmp}"}/graal-probe"
mkdir -p "$graal_probe_dir" && cd "$graal_probe_dir" || exit 0
graal_probe_type=${shq(connectionProbe.type)}
graal_probe_host=${shq(connectionProbe.host)}
graal_probe_port=${connectionProbe.port?c}
graal_probe_seconds=${connectionProbe.seconds?c}

graal_probe_now_us() {
  printf '%s' "$EPOCHREALTIME" | tr -d '.,'
}
graal_probe_t0="$(graal_probe_now_us)"

# The client's message → the EXPLICIT failure (most precise first). Messages of Hadoop 3.4, of the Hive
# client of Spark 3.5 and of Kafka 4.3, recorded on test bench K0 (ADR 0114).
graal_probe_classify() {
  if grep -qiE 'Server not found in Kerberos database|UNKNOWN_SERVER|S_PRINCIPAL_UNKNOWN' "$1"; then echo service_principal_unknown
  elif grep -qiE 'Clock skew too great|CLOCK_SKEW' "$1"; then echo clock_skew
  elif grep -qiE 'Failed to find any Kerberos tgt|No valid credentials provided|Unable to obtain password|Could not login|LoginException|TGT has expired|Ticket expired' "$1"; then echo ticket
  elif grep -qiE 'AccessControlException|Permission denied|Not authorized|AuthorizationException' "$1"; then echo denied
  elif grep -qiE 'GSS initiate failed|SaslAuthenticationException|Authentication failed|SIMPLE authentication is not enabled|Client cannot authenticate|Peer indicated failure|AuthenticationException|Checksum failed|SaslException' "$1"; then echo auth_refused
  elif grep -qiE 'No such file or directory|FileNotFoundException' "$1"; then echo not_found
  elif grep -qiE 'Connection refused|UnknownHost|No route to host|ConnectTimeoutException|connect timed out|Network is unreachable|Timed out waiting for a node|could not be established|Could not connect to meta store|Connection reset|unable to resolve|Name or service not known' "$1"; then echo unreachable
  elif grep -qiE 'TimeoutException|timed out' "$1"; then echo timeout
  else echo failed
  fi
}

# A GRAAL_PROBE line: $1 = ok (true|false), $2 = explicit failure (empty if ok), $3 = count (empty if not applicable).
graal_probe_line() {
  graal_probe_ms=$(( ($(graal_probe_now_us) - graal_probe_t0) / 1000 ))
  graal_probe_error=null
  [ -n "$2" ] && graal_probe_error="\"$2\""
  graal_probe_count=null
  [ -n "$3" ] && graal_probe_count="$3"
  printf 'GRAAL_PROBE {"probe":"kerberos","type":"%s","ok":%s,"error":%s,"count":%s,"latency_ms":%s}\n' \
    "$graal_probe_type" "$1" "$graal_probe_error" "$graal_probe_count" "$graal_probe_ms"
}

# The end of the client's error, for the run's log (never a line that imitates a platform marker).
graal_probe_tail() {
  grep -v 'GRAAL_' "$1" 2>/dev/null | grep -v '^[[:space:]]*$' | tail -n 15 | cut -c 1-300 >&2
}

# End of the operation: $1 = exit code, $2 = output, $3 = error, $4 = count (empty: not applicable).
graal_probe_end() {
  if [ "$1" = 0 ]; then
    graal_probe_line true "" "$4"
  else
    <#-- The Kafka tools write their final error to STANDARD output: both are read. -->
    cat "$3" "$2" > "$graal_probe_dir/all" 2>/dev/null
    graal_probe_tail "$graal_probe_dir/all"
    graal_probe_reason="$(graal_probe_classify "$graal_probe_dir/all")"
    case "$1:$graal_probe_reason" in
      124:failed|137:failed|143:failed) graal_probe_reason=timeout ;;
    esac
    graal_probe_line false "$graal_probe_reason" ""
  fi
  exit 0
}

<#if connectionProbe.type == "hdfs">
<#include "kerberos.hadoop.sh.ftl">
graal_probe_uri="hdfs://$graal_probe_host:"${connectionProbe.rpcPort?c}${shq(connectionProbe.path)}
echo "Connection test: hdfs dfs -ls -d $graal_probe_uri ($GRAAL_KRB5_PRINCIPAL)"
timeout -k 5 "$graal_probe_seconds" hdfs dfs -D ipc.client.connect.max.retries=1 \
  -D ipc.client.connect.max.retries.on.timeouts=1 -D ipc.client.connect.timeout=5000 \
  -ls -d "$graal_probe_uri" > "$graal_probe_dir/out" 2> "$graal_probe_dir/err"
graal_probe_rc=$?
if [ "$graal_probe_rc" = 0 ] && [ ! -s "$graal_probe_dir/out" ]; then
  echo "hdfs dfs -ls -d: empty answer" >> "$graal_probe_dir/err"
  graal_probe_rc=1
fi
graal_probe_end "$graal_probe_rc" "$graal_probe_dir/out" "$graal_probe_dir/err" ""
<#elseif connectionProbe.type == "hive-metastore">
<#include "kerberos.hadoop.sh.ftl">
cat > "$graal_probe_dir/probe_hms.py" <<'GRAAL_PROBE_HMS'
import sys


def main(argv):
    conf = argv[2:]
    from pyspark.sql import SparkSession
    builder = (SparkSession.builder.appName("graal-connection-test")
               .config("spark.ui.enabled", "false")
               .config("spark.sql.catalogImplementation", "hive")
               .config("spark.hadoop.hive.metastore.connect.retries", "1")
               .config("spark.hadoop.hive.metastore.client.socket.timeout", "20s"))
    for key, value in zip(conf[0::2], conf[1::2]):
        builder = builder.config(key, value)
    spark = builder.enableHiveSupport().getOrCreate()
    try:
        databases = spark.catalog.listDatabases()
        with open(argv[1], "w") as out:
            out.write("%d\n" % len(databases))
    finally:
        spark.stop()
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
GRAAL_PROBE_HMS
echo "Connection test: databases of metastore $graal_probe_host:$graal_probe_port ($GRAAL_KRB5_PRINCIPAL)"
<#-- LOCAL Spark like spark.run.sh.ftl (driver on the loopback, working folders under the probe folder); PySpark
     is only importable through spark-submit (PYTHONPATH), not through a bare python3. -->
mkdir -p "$graal_probe_dir/spark-local" "$graal_probe_dir/spark-ivy" "$graal_probe_dir/spark-warehouse"
timeout -k 5 "$graal_probe_seconds" "${r"${SPARK_HOME:-/opt/spark}"}/bin/spark-submit" --master 'local[1]' \
  --conf spark.driver.host=127.0.0.1 --conf spark.driver.bindAddress=127.0.0.1 \
  --conf "spark.local.dir=$graal_probe_dir/spark-local" --conf "spark.jars.ivy=$graal_probe_dir/spark-ivy" \
  --conf "spark.sql.warehouse.dir=$graal_probe_dir/spark-warehouse" --conf spark.eventLog.enabled=false \
  "$graal_probe_dir/probe_hms.py" "$graal_probe_dir/out"<#list connectionProbe.sparkConf as graalConfValue> ${shq(graalConfValue)}</#list> \
  > /dev/null 2> "$graal_probe_dir/err"
graal_probe_rc=$?
graal_probe_count="$(head -n 1 "$graal_probe_dir/out" 2>/dev/null | tr -cd '0-9')"
if [ "$graal_probe_rc" = 0 ] && [ -z "$graal_probe_count" ]; then
  echo "listDatabases: no answer" >> "$graal_probe_dir/err"
  graal_probe_rc=1
fi
graal_probe_end "$graal_probe_rc" "$graal_probe_dir/out" "$graal_probe_dir/err" "$graal_probe_count"
<#elseif connectionProbe.type == "kafka">
graal_kafka_home="${r"${KAFKA_HOME:-/opt/kafka}"}"
export HOME="$graal_probe_dir" KAFKA_HEAP_OPTS=-Xmx256m LOG_DIR="$graal_probe_dir/log"
<#-- The image's /opt/kafka/config is a link to /tmp/kafka/config: without it, the tools have no logging
     configuration and keep their errors quiet (test bench K0, 2026-11-09). -->
mkdir -p "$LOG_DIR" && mkdir -p /tmp/kafka/config 2>/dev/null && cp -R "$graal_kafka_home/config.dist/." /tmp/kafka/config/ 2>/dev/null
printf '%s\n' security.protocol=SASL_PLAINTEXT sasl.mechanism=GSSAPI "sasl.kerberos.service.name="${shq(connectionProbe.serviceName)} \
  'sasl.jaas.config=com.sun.security.auth.module.Krb5LoginModule required useTicketCache=true;' \
  request.timeout.ms=10000 default.api.timeout.ms=15000 > "$graal_probe_dir/client.properties"
<#-- Test bench K4 (2026-11-25): a service ticket refused ON THE CLIENT SIDE (broker principal unknown to the
 KDC) does
     not surface as an exception to the tool, which waits out its timeout ("Timed out waiting for a node
     assignment"): Kafka takes "Server not found in Kerberos database" for a Kerberos error that is
     RETRIED, and the Selector only says it at DEBUG ("Connection with … disconnected", SaslException) — a
     definitive refusal, on the other hand, at INFO ("Failed authentication with …"). Tool logging: WARN,
     the Selector at DEBUG and the authenticator at INFO, on the error output that the probe classifies. -->
printf '%s\n' 'status = error' 'appender.err.type = Console' 'appender.err.name = ERR' 'appender.err.target = SYSTEM_ERR' \
  'appender.err.layout.type = PatternLayout' 'appender.err.layout.pattern = %p %m (%c)%n' 'rootLogger.level = WARN' \
  'rootLogger.appenderRef.err.ref = ERR' 'logger.selector.name = org.apache.kafka.common.network.Selector' \
  'logger.selector.level = DEBUG' 'logger.sasl.name = org.apache.kafka.common.security.authenticator' 'logger.sasl.level = INFO' \
  > "$graal_probe_dir/log4j2.properties"
export KAFKA_LOG4J_OPTS="-Dlog4j2.configurationFile=$graal_probe_dir/log4j2.properties"
echo "Connection test: metadata of broker $graal_probe_host:$graal_probe_port ($GRAAL_KRB5_PRINCIPAL)"
timeout -k 5 "$graal_probe_seconds" "$graal_kafka_home/bin/kafka-topics.sh" --bootstrap-server "$graal_probe_host:$graal_probe_port" \
  --command-config "$graal_probe_dir/client.properties" --list > "$graal_probe_dir/out" 2> "$graal_probe_dir/err"
graal_probe_rc=$?
graal_probe_end "$graal_probe_rc" "$graal_probe_dir/out" "$graal_probe_dir/err" "$(grep -c . "$graal_probe_dir/out" 2>/dev/null)"
<#else>
graal_probe_line false config ""
</#if>
