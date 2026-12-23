<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- apachesqoop (registry §0, lot L04; ADR 0045, SqoopCommand, JvmRuntimeMode): the job's Sqoop line
     executed by graal's Sqoop FAÇADE (sqoop.facade.py.ftl) — Spark JDBC in LOCAL mode (local[N]) in
     the `spark` image, to an s3a:// or local directory, or an Iceberg table of the `graal` catalog
     (--hive-import). The original Sqoop 1.4.7 does not run on Hadoop 3.4 (ADR 0045). The line is split
     by graal-api into words, each inert here (`shq`, SEC-5). The password is never passed on the line:
     `password_env` names a job secret, read from the environment by the façade.
     S3A (2026-10-19): a --target-dir/--warehouse-dir in s3a://<bucket> that the job identity may read and
     write (HadoopS3Access, low-code rules) receives the S3A configuration as spark.hadoop.fs.s3a.* — endpoint,
     region, path style, credentials provider of the ENVIRONMENT (AWS_* through secretKeyRef of the run's
     Secret, job.yaml.ftl, ADR 0025): no key on the command line or in the ConfigMap.
     Connection (connection_id, 2026-10-19, SqoopConnections): --connect and --username come from the project's
     data connection; the password arrives in GRAAL_SQOOP_PASSWORD through secretKeyRef of the run's Secret,
     and the façade reads it through --password-env (never on the line, never in the ConfigMap). -->
<#assign jr = jvmRuntime>
#!/bin/bash
<#include "debug.sh.ftl">
<#include "jvm.prelude.sh.ftl">
<#-- ADR 0114, K1 (2026-11-23): the run's kerberized Hadoop client (core-site.xml, namenode principal). -->
<#include "kerberos.hadoop.sh.ftl">
mkdir -p /tmp/spark-local /tmp/spark-ivy /tmp/spark-warehouse /tmp/graal-sqoop
cat > /tmp/graal-sqoop/sqoop_facade.py <<'GRAAL_SQOOP_FACADE'
<#include "sqoop.facade.py.ftl">
GRAAL_SQOOP_FACADE
<#assign icebergEphemeral = true>
<#include "catalog.spark.sh.ftl">
<#include "lineage.spark.sh.ftl">
<@lineageSetup/>
<#include "spark.distributed.submit.ftl">
<#if sparkDistributed??>
<#-- ADR 0105, lot H7: the façade on the run's standalone Spark cluster (ADR 0047); import into Iceberg only
     (--hive-import, JobManager.checkDistributedSqoop: the workers do not have the bucket keys). -->
<@sparkWaitMaster sd=sparkDistributed/>
echo "Running (sqoop "${shq(jr.sqoopWords[0])}" through the Spark JDBC façade, distributed: ${sparkDistributed.workers?c} workers x ${sparkDistributed.workerCores?c} cores, driver ${jr.driverMemoryMb?c}m)..."
<#else>
echo "Running (sqoop "${shq(jr.sqoopWords[0])}" through the Spark JDBC façade, local[${jr.cpus?c}], driver ${jr.driverMemoryMb?c}m)..."
</#if>
/opt/spark/bin/spark-submit \
  <#if sparkDistributed??>
  --master ${shq(sparkDistributed.masterUrl)} \
  --deploy-mode client \
  --driver-memory ${jr.driverMemoryMb?c}m \
  <@sparkDistributedConf sd=sparkDistributed/>
  <#else>
  --master local[${jr.cpus?c}] \
  --deploy-mode client \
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
  <#if hadoopS3??>
  <#list hadoopS3 as name, value>
  --conf ${shq("spark.hadoop." + name + "=" + value)} \
  </#list>
  </#if>
  "${r"${CATALOG[@]}"}" \
  "${r"${LINEAGE[@]}"}" \
  /tmp/graal-sqoop/sqoop_facade.py \
  <#list jr.sqoopWords as word>
  ${shq(word)} \
  </#list>
  <#if sqoopConnection??>
  --connect ${shq(sqoopConnection.url)} \
  <#if sqoopConnection.username?has_content>
  --username ${shq(sqoopConnection.username)} \
  </#if>
  <#if sqoopConnection.passwordEnv?has_content>
  --password-env ${shq(sqoopConnection.passwordEnv)} \
  </#if>
  </#if>
  <#if jr.passwordEnv?has_content>
  --password-env ${shq(jr.passwordEnv)} \
  </#if>
  <#if sqoopLastValue??>
  --last-value ${shq(sqoopLastValue)} \
  </#if>
  <#list (job.parameters![]) + (run.parameters![]) as parameter>
  ${shq(parameter)} \
  </#list>
  ;
EXIT_CODE=$?
<@lineageReprint/>
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
