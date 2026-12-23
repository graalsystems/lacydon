<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- hive (registry §0, lot L04; JvmRuntimeMode): the job's HiveQL executed by `spark-sql` in LOCAL
     mode (one pod, local[N]) in the `spark` image. No Thrift metastore: the default catalog
     `graal` is the tenant's Iceberg catalog (REST façade of graal-api, ADR 0029, RUN token
     dropped in /workspace/secrets/iceberg.json, remote S3 signing: no key in the pod), and
     otherwise (façade disabled, identity without permission) an EPHEMERAL Iceberg catalog under /tmp, named in
     the log. The script is written line by line, each line an inert word (`shq`, SEC-5); it is
     read by spark-sql, never by a shell. -->
<#assign jr = jvmRuntime>
#!/bin/bash
<#include "debug.sh.ftl">
<#include "jvm.prelude.sh.ftl">
<#-- ADR 0114, K1 (2026-11-23): the run's kerberized Hadoop client (core-site.xml, namenode principal). -->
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
printf 'Hive: conf ignored (not applicable in a single pod): %s\n' ${shq(jr.ignoredConf?join(", "))}
</#if>
<#if (jr.reservedConf![])?has_content>
printf 'Hive: conf reserved by the platform, ignored (masking of run secrets in the logs): %s\n' ${shq(jr.reservedConf?join(", "))}
</#if>
<#include "spark.distributed.submit.ftl">
<#if sparkDistributed??>
<#-- ADR 0105, lot H7: the HiveQL on the run's standalone Spark cluster (master and workers created by graal-api,
     ADR 0047); spark-sql is the driver, in client mode, in this pod. -->
<@sparkWaitMaster sd=sparkDistributed/>
echo "Running (distributed spark-sql, ${sparkDistributed.workers?c} workers x ${sparkDistributed.workerCores?c} cores, driver ${jr.driverMemoryMb?c}m)..."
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
