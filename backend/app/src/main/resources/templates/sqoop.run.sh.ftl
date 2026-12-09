<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- apachesqoop (registre §0, lot L04 ; ADR 0045, SqoopCommand, JvmRuntimeMode) : la ligne Sqoop du job
     exécutée par la FAÇADE Sqoop de graal (sqoop.facade.py.ftl) — Spark JDBC en mode LOCAL (local[N]) dans
     l'image `spark`, vers un répertoire s3a:// ou local, ou une table Iceberg du catalogue `graal`
     (--hive-import). Sqoop 1.4.7 d'origine ne tourne pas sur Hadoop 3.4 (ADR 0045). La ligne est découpée
     par graal-api en mots, chacun inerte ici (`shq`, SEC-5). Le mot de passe ne passe jamais sur la ligne :
     `password_env` nomme un secret du job, lu dans l'environnement par la façade.
     S3A (2026-10-19) : un --target-dir/--warehouse-dir en s3a://<bucket> que l'identité du job peut lire et
     écrire (HadoopS3Access, règles du low-code) reçoit la configuration S3A en spark.hadoop.fs.s3a.* — endpoint,
     région, style de chemin, fournisseur d'identifiants de l'ENVIRONNEMENT (AWS_* par secretKeyRef du Secret du
     run, job.yaml.ftl, ADR 0025) : aucune clé sur la ligne de commande ni dans la ConfigMap.
     Connexion (connection_id, 2026-10-19, SqoopConnections) : --connect et --username viennent de la connexion
     de données du projet ; le mot de passe arrive en GRAAL_SQOOP_PASSWORD par secretKeyRef du Secret du run,
     et la façade le lit par --password-env (jamais sur la ligne, jamais dans la ConfigMap). -->
<#assign jr = jvmRuntime>
#!/bin/bash
<#include "debug.sh.ftl">
<#include "jvm.prelude.sh.ftl">
<#-- ADR 0114, K1 (2026-11-23) : le client Hadoop kerbérisé du run (core-site.xml, principal du namenode). -->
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
<#-- ADR 0105, lot H7 : la façade sur le cluster Spark standalone du run (ADR 0047) ; import vers Iceberg seulement
     (--hive-import, JobManager.checkDistributedSqoop : les workers n'ont pas les clés du bucket). -->
<@sparkWaitMaster sd=sparkDistributed/>
echo "Running (sqoop "${shq(jr.sqoopWords[0])}" par la façade Spark JDBC, distribuée : ${sparkDistributed.workers?c} workers x ${sparkDistributed.workerCores?c} cores, driver ${jr.driverMemoryMb?c}m)..."
<#else>
echo "Running (sqoop "${shq(jr.sqoopWords[0])}" par la façade Spark JDBC, local[${jr.cpus?c}], driver ${jr.driverMemoryMb?c}m)..."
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
