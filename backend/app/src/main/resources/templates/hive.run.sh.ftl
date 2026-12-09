<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- hive (registre §0, lot L04 ; JvmRuntimeMode) : le HiveQL du job exécuté par `spark-sql` en mode
     LOCAL (un pod, local[N]) dans l'image `spark`. Pas de metastore Thrift : le catalogue par défaut
     `graal` est le catalogue Iceberg du locataire (façade REST de graal-api, ADR 0029, jeton DU RUN
     déposé dans /workspace/secrets/iceberg.json, signature S3 déportée : aucune clé dans le pod), et à
     défaut (façade coupée, identité sans droit) un catalogue Iceberg ÉPHÉMÈRE sous /tmp, nommé dans le
     journal. Le script est écrit ligne par ligne, chaque ligne un mot inerte (`shq`, SEC-5) ; il est
     lu par spark-sql, jamais par un shell. -->
<#assign jr = jvmRuntime>
#!/bin/bash
<#include "debug.sh.ftl">
<#include "jvm.prelude.sh.ftl">
<#-- ADR 0114, K1 (2026-11-23) : le client Hadoop kerbérisé du run (core-site.xml, principal du namenode). -->
<#include "kerberos.hadoop.sh.ftl">
mkdir -p /tmp/spark-local /tmp/spark-ivy /tmp/spark-warehouse /tmp/graal-hive
printf '%s\n' \
<#list job.options.lines as line>
  ${shq(line)} \
</#list>
  > /tmp/graal-hive/query.sql
<#assign icebergEphemeral = true>
<#include "catalog.spark.sh.ftl">
<#include "lineage.spark.sh.ftl">
<@lineageSetup listeners=(jr.extraListeners!"")/>
if [ "$GRAAL_ICEBERG_NS" = default ]; then
  printf 'CREATE NAMESPACE IF NOT EXISTS graal.default;\n' > /tmp/graal-hive/run.sql
else
  : > /tmp/graal-hive/run.sql
fi
printf 'USE graal.%s;\n' "$GRAAL_ICEBERG_NS" >> /tmp/graal-hive/run.sql
cat /tmp/graal-hive/query.sql >> /tmp/graal-hive/run.sql
<#if jr.ignoredConf?has_content>
printf 'Hive : conf ignorée (sans objet dans un seul pod) : %s\n' ${shq(jr.ignoredConf?join(", "))}
</#if>
<#if (jr.reservedConf![])?has_content>
printf 'Hive : conf réservée à la plateforme, ignorée (masquage des secrets du run dans les journaux) : %s\n' ${shq(jr.reservedConf?join(", "))}
</#if>
<#include "spark.distributed.submit.ftl">
<#if sparkDistributed??>
<#-- ADR 0105, lot H7 : le HiveQL sur le cluster Spark standalone du run (master et workers créés par graal-api,
     ADR 0047) ; spark-sql est le driver, en mode client, dans ce pod. -->
<@sparkWaitMaster sd=sparkDistributed/>
echo "Running (spark-sql distribué, ${sparkDistributed.workers?c} workers x ${sparkDistributed.workerCores?c} cores, driver ${jr.driverMemoryMb?c}m)..."
<#else>
echo "Running (spark-sql local[${jr.cores?c}], driver ${jr.driverMemoryMb?c}m)..."
</#if>
/opt/spark/bin/spark-sql \
  <#if sparkDistributed??>
  --master ${shq(sparkDistributed.masterUrl)} \
  --deploy-mode client \
  --driver-memory ${jr.driverMemoryMb?c}m \
  <@sparkDistributedConf sd=sparkDistributed/>
  <#else>
  --master local[${jr.cores?c}] \
  --driver-memory ${jr.driverMemoryMb?c}m \
  --conf spark.driver.host=127.0.0.1 \
  --conf spark.driver.bindAddress=127.0.0.1 \
  </#if>
  --conf spark.local.dir=/tmp/spark-local \
  --conf spark.jars.ivy=/tmp/spark-ivy \
  --conf spark.sql.warehouse.dir=/tmp/spark-warehouse \
  --conf spark.ui.enabled=false \
  --conf spark.eventLog.enabled=false \
  --conf spark.app.id=${shq(run.id)} \
  --conf spark.app.name=${shq(job.name + " (" + run.id + ")")} \
  <#list jr.conf as key, value>
  <#if !(sparkDistributed?? && sparkDistributed.reserved?seq_contains(key))>
  --conf ${shq(key + "=" + value)} \
  </#if>
  </#list>
  "${r"${CATALOG[@]}"}" \
  "${r"${LINEAGE[@]}"}" \
  -f /tmp/graal-hive/run.sql
EXIT_CODE=$?
<@lineageReprint/>
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
