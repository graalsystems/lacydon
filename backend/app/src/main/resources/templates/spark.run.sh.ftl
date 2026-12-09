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
<#-- Spark LOCAL (décision D1, 2026-09-29) : un seul pod, `--master local[N]`, N = cœurs de l'instance
     du pod. Plus de `k8s://` ni de `--deploy-mode cluster` : ni ServiceAccount par job, ni pod
     template, ni executor Kubernetes (SparkLocalMode, backend/CLAUDE.md dette 25).
     Le rootfs est en lecture seule : tout ce que Spark écrit va sous /tmp (emptyDir).
     Les valeurs utilisateur (conf, fichiers, paramètres) sont passées entre apostrophes : `shq`
     (FreemarkerRenderer, SEC-5). -->
<#assign sl = sparkLocal>
#!/bin/bash
<#include "debug.sh.ftl">
<#-- #449 (2026-10-29) : les secrets du job en variables d'environnement, et le suivi MLflow, comme python,
     bash et la JVM — un driver Spark n'avait que /workspace/secrets/unseal.properties. Pas de
     catalog.python.sh.ftl : le driver lit le catalogue par Spark (catalog.spark.sh.ftl, plus bas), et le module
     graal recopierait ~250 lignes dans chaque run.sh. -->
<#include "secrets.env.sh.ftl">
<#include "mlflow.env.sh.ftl">
mkdir -p ${sl.scratch}/spark-local ${sl.scratch}/spark-ivy ${sl.scratch}/spark-warehouse
cd /workspace
<#include "kerberos.hadoop.sh.ftl">
<#-- Le catalogue Iceberg `graal` du locataire (lot 0, volet moteurs) : tableau CATALOG (`--properties-file`,
     le jeton du run n'est jamais sur la ligne de commande), en local comme en distribué — les exécuteurs reçoivent la conf du driver, et chacun signe ses lectures S3 par la façade
     avec le jeton du run (les pods du run joignent graal-api, NetworkPolicy du run). -->
<#include "catalog.spark.sh.ftl">
<#include "lineage.spark.sh.ftl">
<@lineageSetup listeners=(sl.extraListeners!"")/>
<#include "spark.distributed.submit.ftl">
<#if sl.ignoredConf?has_content>
printf 'Spark local : conf ignorée (sans objet dans un seul pod) : %s\n' ${shq(sl.ignoredConf?join(", "))}
</#if>
<#if (sl.reservedConf![])?has_content>
printf 'Spark : conf réservée à la plateforme, ignorée (masquage des secrets du run dans les journaux) : %s\n' ${shq(sl.reservedConf?join(", "))}
</#if>
<#if sparkDistributed??>
<#assign sd = sparkDistributed>
<#-- Spark DISTRIBUÉ (2026-10-10, F4.1, ADR 0047) : master et workers standalone du run, créés par
     graal-api ; le driver est ici, en mode client. On attend que le master écoute (borné). -->
<#-- Le driver exige spark.authenticate.secret en CONF (les démons, eux, lisent _SPARK_AUTH_SECRET) :
     AJOUTÉ au fichier de propriétés 0600 du catalogue (catalog.spark.sh.ftl, /tmp, emptyDir) — spark-submit
     n'en lit qu'un —, jamais la ligne de commande. Spark le masque dans ses journaux (spark.redaction.regex,
     que la conf de l'utilisateur ne peut pas redéfinir : SparkLocalMode). -->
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
