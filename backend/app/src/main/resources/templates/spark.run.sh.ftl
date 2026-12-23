<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- LOCAL Spark (decision D1, 2026-09-29): a single pod, `--master local[N]`, N = cores of the pod's
     instance. No more `k8s://` or `--deploy-mode cluster`: no per-job ServiceAccount, no pod
     template, no Kubernetes executor (SparkLocalMode, backend/CLAUDE.md debt 25).
     The rootfs is read-only: everything Spark writes goes under /tmp (emptyDir).
     The user values (conf, files, parameters) are passed between single quotes: `shq`
     (FreemarkerRenderer, SEC-5). -->
<#assign sl = sparkLocal>
#!/bin/bash
<#include "debug.sh.ftl">
<#-- #449 (2026-10-29): the job secrets as environment variables, and MLflow tracking, like python,
     bash and the JVM — a Spark driver only had /workspace/secrets/unseal.properties. No
     catalog.python.sh.ftl: the driver reads the catalog through Spark (catalog.spark.sh.ftl, below), and the
     graal module would copy ~250 lines into every run.sh. -->
<#include "secrets.env.sh.ftl">
<#include "mlflow.env.sh.ftl">
mkdir -p ${sl.scratch}/spark-local ${sl.scratch}/spark-ivy ${sl.scratch}/spark-warehouse
cd /workspace
<#include "kerberos.hadoop.sh.ftl">
<#-- The tenant's `graal` Iceberg catalog (lot 0, engines part): CATALOG array (`--properties-file`,
     the run token is never on the command line), local as well as distributed — the executors receive the driver
     conf, and each signs its S3 reads through the façade with the run token (the run's pods reach graal-api,
     run NetworkPolicy). -->
<#include "catalog.spark.sh.ftl">
<#include "lineage.spark.sh.ftl">
<@lineageSetup listeners=(sl.extraListeners!"")/>
<#include "spark.distributed.submit.ftl">
<#if sl.ignoredConf?has_content>
printf 'Local Spark: conf ignored (not applicable in a single pod): %s\n' ${shq(sl.ignoredConf?join(", "))}
</#if>
<#if (sl.reservedConf![])?has_content>
printf 'Spark: conf reserved by the platform, ignored (masking of run secrets in the logs): %s\n' ${shq(sl.reservedConf?join(", "))}
</#if>
<#if sparkDistributed??>
<#assign sd = sparkDistributed>
<#-- DISTRIBUTED Spark (2026-10-10, F4.1, ADR 0047): standalone master and workers of the run, created by
     graal-api; the driver is here, in client mode. We wait for the master to listen (bounded). -->
<#-- The driver requires spark.authenticate.secret as CONF (the daemons read _SPARK_AUTH_SECRET):
     ADDED to the 0600 properties file of the catalog (catalog.spark.sh.ftl, /tmp, emptyDir) — spark-submit
     only reads one —, never the command line. Spark masks it in its logs (spark.redaction.regex,
     which the user conf cannot redefine: SparkLocalMode). -->
<@sparkWaitMaster sd=sd/>
echo "Submitting (standalone, ${sd.workers?c} workers x ${sd.workerCores?c} cores, executor ${sd.executorMemoryMb?c}m, driver ${sl.driverMemoryMb?c}m)..."
/opt/spark/bin/spark-submit \
  --master ${shq(sd.masterUrl)} \
  --deploy-mode client \
  --verbose \
  --driver-memory ${sl.driverMemoryMb?c}m \
  <@sparkDistributedConf sd=sd/>
<#else>
echo "Submitting (local[${sl.cores?c}], driver ${sl.driverMemoryMb?c}m)..."
/opt/spark/bin/spark-submit \
  --master local[${sl.cores?c}] \
  --deploy-mode client \
  --verbose \
  --driver-memory ${sl.driverMemoryMb?c}m \
</#if>
  <#if job.options.mainClassName?has_content>
  --class ${shq(job.options.mainClassName)} \
  </#if>
  <#if py_files?has_content>
  --py-files ${shq(py_files?map(pyFile -> "/workspace/" + pyFile.name)?join(","))} \
  </#if>
  <#if !sparkDistributed??>
  --conf spark.driver.host=127.0.0.1 \
  --conf spark.driver.bindAddress=127.0.0.1 \
  </#if>
  --conf spark.local.dir=${sl.scratch}/spark-local \
  --conf spark.jars.ivy=${sl.scratch}/spark-ivy \
  --conf spark.sql.warehouse.dir=${sl.scratch}/spark-warehouse \
  --conf spark.ui.port=4040 \
  --conf spark.files.overwrite=true \
  --conf spark.app.id=${shq(run.id)} \
  --conf spark.app.name=${shq(job.name + " (" + run.id + ")")} \
  --conf spark.logConf=true \
  --conf spark.eventLog.enabled=false \
  "${r"${CATALOG[@]}"}" \
  "${r"${LINEAGE[@]}"}" \
  <#if job.metadata.any()['secure']??>
  --conf spark.io.encryption.enabled=true \
  --conf spark.io.encryption.keySizeBits=256 \
  --conf spark.io.encryption.keygen.algorithm=HmacSHA256 \
  </#if>
  <#list sl.conf as key, value>
  <#if !(sparkDistributed?? && sparkDistributed.reserved?seq_contains(key))>
  --conf ${shq(key + "=" + value)} \
  </#if>
  </#list>
  <#if job.options.libraries?has_content>
  --packages ${shq(job.options.libraries?join(","))} \
  </#if>
  ${shq("/workspace/" + main_file.name)}<#list (job.parameters![]) + (run.parameters![]) as parameter> ${shq(parameter)}</#list>
EXIT_CODE=$?
<@lineageReprint/>
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
