<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%

 ADR 0114, lot K4 (2026-11-25) : le run du TEST d'une connexion KERBÉRISÉE (hdfs, hive-metastore, kafka). graal-api ne
 parle plus Kerberos : ce run porte le ticket de la connexion comme un run ordinaire qui la cite (init-container kinit,
 sidecar krb5-renew, cache et krb5.conf en LECTURE SEULE : _kerberos.ftl) et fait le geste MINIMAL du type, sur l'image
 de runtime qui porte son client :

   hdfs            image `hadoop`  : hdfs dfs -ls -d <chemin> sur le RPC du namenode (getFileInfo), core-site.xml de
                                     kerberos.hadoop.sh.ftl (authentification kerberos, principal du namenode) ;
   hive-metastore  image `spark`   : la liste des bases par le client Hive de Spark (SASL GSSAPI), avec la conf d'un run
                                     (HiveMetastoreConnections.conf : URI, principal, client 3.1 pour un Hive 4) ;
   kafka           image `kafka`   : les métadonnées du broker (kafka-topics.sh --list) en SASL_PLAINTEXT/GSSAPI, le
                                     ticket lu dans le cache (useTicketCache), aucune keytab.

 Rien ne vient du job (ni debug, ni secrets, ni code) ; aucun secret n'est lu ici. Chaque valeur de la connexion est un
 mot shell inerte (`shq`). Sortie : la fin de l'erreur du client (lignes GRAAL_* retirées), puis UNE ligne
 `GRAAL_PROBE {"probe":"kerberos","type","ok","error","count","latency_ms"}` — `error` d'une liste FERMÉE
 (ConnectionTestRuns.KERBEROS_ERRORS), nettoyée encore par graal-api. Un ticket refusé n'arrive jamais ici : le
 conteneur ne démarre pas, la raison KERBEROS_* de l'événement failed fait le résultat. Code de sortie 0.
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

# Le message du client → l'échec NOMMÉ (le plus précis d'abord). Messages de Hadoop 3.4, du client Hive de Spark 3.5 et
# de Kafka 4.3, relevés au banc K0 (ADR 0114).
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

# Une ligne GRAAL_PROBE : $1 = ok (true|false), $2 = échec nommé (vide si ok), $3 = compte (vide si sans objet).
graal_probe_line() {
  graal_probe_ms=$(( ($(graal_probe_now_us) - graal_probe_t0) / 1000 ))
  graal_probe_error=null
  [ -n "$2" ] && graal_probe_error="\"$2\""
  graal_probe_count=null
  [ -n "$3" ] && graal_probe_count="$3"
  printf 'GRAAL_PROBE {"probe":"kerberos","type":"%s","ok":%s,"error":%s,"count":%s,"latency_ms":%s}\n' \
    "$graal_probe_type" "$1" "$graal_probe_error" "$graal_probe_count" "$graal_probe_ms"
}

# La fin de l'erreur du client, pour le journal du run (jamais une ligne qui imite un marqueur de la plateforme).
graal_probe_tail() {
  grep -v 'GRAAL_' "$1" 2>/dev/null | grep -v '^[[:space:]]*$' | tail -n 15 | cut -c 1-300 >&2
}

# Fin du geste : $1 = code de sortie, $2 = sortie, $3 = erreur, $4 = compte (vide : sans objet).
graal_probe_end() {
  if [ "$1" = 0 ]; then
    graal_probe_line true "" "$4"
  else
    <#-- Les outils Kafka écrivent leur erreur finale sur la sortie STANDARD : les deux sont lues. -->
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
echo "Test de connexion : hdfs dfs -ls -d $graal_probe_uri ($GRAAL_KRB5_PRINCIPAL)"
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
echo "Test de connexion : bases du métastore $graal_probe_host:$graal_probe_port ($GRAAL_KRB5_PRINCIPAL)"
<#-- Spark LOCAL comme spark.run.sh.ftl (pilote sur la boucle, dossiers de travail sous le dossier de la sonde) ; PySpark
     n'est importable que par spark-submit (PYTHONPATH), pas par un python3 nu. -->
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
<#-- /opt/kafka/config de l'image est un lien vers /tmp/kafka/config : sans lui, les outils n'ont aucune configuration de
     journal et taisent leurs erreurs (banc K0, 2026-11-09). -->
mkdir -p "$LOG_DIR" && mkdir -p /tmp/kafka/config 2>/dev/null && cp -R "$graal_kafka_home/config.dist/." /tmp/kafka/config/ 2>/dev/null
printf '%s\n' security.protocol=SASL_PLAINTEXT sasl.mechanism=GSSAPI "sasl.kerberos.service.name="${shq(connectionProbe.serviceName)} \
  'sasl.jaas.config=com.sun.security.auth.module.Krb5LoginModule required useTicketCache=true;' \
  request.timeout.ms=10000 default.api.timeout.ms=15000 > "$graal_probe_dir/client.properties"
<#-- Banc K4 (2026-11-25) : un ticket de service refusé CÔTÉ CLIENT (principal du broker inconnu du KDC) ne remonte pas en
     exception à l'outil, qui attend son délai (« Timed out waiting for a node assignment ») : Kafka tient « Server not found
     in Kerberos database » pour une erreur Kerberos qu'on RÉESSAIE, et le Selector ne la dit qu'en DEBUG (« Connection with
     … disconnected », SaslException) — un refus définitif, lui, en INFO (« Failed authentication with … »). Journal des
     outils : WARN, le Selector en DEBUG et l'authentificateur en INFO, sur la sortie d'erreur que la sonde classe. -->
printf '%s\n' 'status = error' 'appender.err.type = Console' 'appender.err.name = ERR' 'appender.err.target = SYSTEM_ERR' \
  'appender.err.layout.type = PatternLayout' 'appender.err.layout.pattern = %p %m (%c)%n' 'rootLogger.level = WARN' \
  'rootLogger.appenderRef.err.ref = ERR' 'logger.selector.name = org.apache.kafka.common.network.Selector' \
  'logger.selector.level = DEBUG' 'logger.sasl.name = org.apache.kafka.common.security.authenticator' 'logger.sasl.level = INFO' \
  > "$graal_probe_dir/log4j2.properties"
export KAFKA_LOG4J_OPTS="-Dlog4j2.configurationFile=$graal_probe_dir/log4j2.properties"
echo "Test de connexion : métadonnées du broker $graal_probe_host:$graal_probe_port ($GRAAL_KRB5_PRINCIPAL)"
timeout -k 5 "$graal_probe_seconds" "$graal_kafka_home/bin/kafka-topics.sh" --bootstrap-server "$graal_probe_host:$graal_probe_port" \
  --command-config "$graal_probe_dir/client.properties" --list > "$graal_probe_dir/out" 2> "$graal_probe_dir/err"
graal_probe_rc=$?
graal_probe_end "$graal_probe_rc" "$graal_probe_dir/out" "$graal_probe_dir/err" "$(grep -c . "$graal_probe_dir/out" 2>/dev/null)"
<#else>
graal_probe_line false config ""
</#if>
