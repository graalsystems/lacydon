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
<#-- Flink LOCAL (ADR 0044 ; fiche orchestrateur-runs.md §3.9, « Local » ; LocalRuntimeMode) :
     `flink run -t local`, un mini-cluster (JobManager + un TaskManager) dans la JVM du client, DANS
     le pod du run. Plus de `run-application --target kubernetes-application` : ce mode créait ses
     pods en appelant l'apiserver, avec un ServiceAccount, un jeton et un kubeconfig par job (règle 8,
     ADR 0018). Slots et parallélisme = cœurs de l'instance du pod ; -Xmx = 70 % de sa mémoire.
     Le rootfs est en lecture seule : configuration copiée, journaux et io.tmp.dirs sous /tmp.
     Valeurs utilisateur (conf, classe, fichiers, paramètres) : un mot inerte chacune (`shq`, SEC-5). -->
<#assign lr = localRuntime>
#!/bin/bash
<#include "debug.sh.ftl">
[ -w "${r"${HOME:-/nonexistent}"}" ] || export HOME=/tmp/graal-home
mkdir -p "$HOME" /tmp/flink-conf /tmp/flink-log /tmp/flink-tmp
cp -r /opt/flink/conf/. /tmp/flink-conf/
<#-- Le client écrit ses journaux par log4j-cli.properties (un fichier) : le mode local y mettrait aussi
     ceux du job. La configuration console les rend lisibles par `kubectl logs` et le suivi des runs. -->
cp /opt/flink/conf/log4j-console.properties /tmp/flink-conf/log4j-cli.properties
export FLINK_CONF_DIR=/tmp/flink-conf
export FLINK_LOG_DIR=/tmp/flink-log
export JVM_ARGS="-Xmx${lr.flinkHeapMb?c}m -Djava.io.tmpdir=/tmp/flink-tmp"
cd /workspace
<#-- ADR 0114, K1 (2026-11-23) : le client (et, en local, le mini-cluster de sa JVM) lit HDFS avec le ticket du pod :
     core-site.xml kerbérisé (HADOOP_CONF_DIR, lu par le module Hadoop de Flink), connexion par le cache, sans jetons de
     délégation (chaque pod du cluster du run a son propre ticket). -->
<#include "kerberos.hadoop.sh.ftl">
<#-- Le catalogue Iceberg `graal` du locataire (lot 0, volet moteurs) : catalog/flink.sql, GÉNÉRÉ par
     l'init-container pull-secrets-and-files depuis la source unique iceberg.json (jeton DU RUN, signature
     S3 déportée), désigné par GRAAL_FLINK_CATALOG_SQL. Le job le joue sur son TableEnvironment
     (`tEnv.executeSql(Files.readString(Path.of(System.getenv("GRAAL_FLINK_CATALOG_SQL"))))`, puis
     `useCatalog("graal")`). Un catalog store passé en -D n'est PAS lu par le TableEnvironment d'un jar
     (mesuré sur Flink 1.20.5 le 2026-10-19). Les TaskManagers rechargent le catalogue avec les mêmes
     propriétés (pods du run, NetworkPolicy du run). -->
if [ -s /workspace/secrets/catalog/flink.sql ]; then
  export GRAAL_FLINK_CATALOG_SQL=/workspace/secrets/catalog/flink.sql
  echo "Catalogue Iceberg graal du locataire : $GRAAL_FLINK_CATALOG_SQL (CREATE CATALOG graal)"
else
  echo "Aucun jeton de catalogue pour ce run : catalogue Iceberg graal non configuré (identité sans droit /catalog/read, ou façade coupée)"
fi
<#if flinkCluster??>
<#-- Cluster STANDALONE du run (ADR 0044, seconde étape ; RunFlinkCluster) : ce pod n'est que le client.
     Il attend le JobManager et ses TaskManagers, soumet en mode attaché, et rend le code de sortie du job. -->
mkdir -p /tmp/graal-tmp
<#include "flink.wait.sh.ftl">
<#if lr.flinkIgnoredConf?has_content>
printf 'Flink standalone : conf ignoree (fixee par le cluster du run) : %s\n' ${shq(lr.flinkIgnoredConf?join(", "))}
</#if>
echo "Running (flink standalone, ${flinkCluster.taskManagers?c} TaskManager(s), parallelisme ${flinkCluster.parallelism?c})..."
/opt/flink/bin/flink run -m ${shq(flinkCluster.restAddress)} \
  -p ${flinkCluster.parallelism?c} \
<#else>
<#if lr.flinkIgnoredConf?has_content>
printf 'Flink local : conf ignoree (sans objet dans un seul pod) : %s\n' ${shq(lr.flinkIgnoredConf?join(", "))}
</#if>
echo "Running (flink local, ${lr.cpus?c} slot(s), heap ${lr.flinkHeapMb?c}m)..."
/opt/flink/bin/flink run -t local \
  -Dtaskmanager.numberOfTaskSlots=${lr.cpus?c} \
  -Dparallelism.default=${lr.cpus?c} \
</#if>
  -Dio.tmp.dirs=/tmp/flink-tmp \
  <#if kerberos??>
  -Dsecurity.kerberos.login.use-ticket-cache=true \
  -Dsecurity.delegation.tokens.enabled=false \
  </#if>
  <#list lr.flinkConf as key, value>
  ${shq("-D" + key + "=" + value)} \
  </#list>
  <#if !flinkCluster??>
  <#list (libraries![]) as library>
  <#if library.name?? && library.name?ends_with(".jar")>
  -C ${shq("file:///workspace/" + library.name)} \
  </#if>
  </#list>
  </#if>
  <#if job.options.mainClassName?has_content>
  -c ${shq(job.options.mainClassName)} \
  </#if>
  ${shq("/workspace/" + main_file.name)}<#list (job.parameters![]) + (run.parameters![]) as parameter> ${shq(parameter)}</#list>
EXIT_CODE=$?
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
