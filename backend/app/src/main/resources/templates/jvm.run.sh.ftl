<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Pod JVM générique (registre §0, lot L04 ; JvmRuntimeMode) : spring-batch, spring-cloud-data-flow et
     akka-data-pipeline (Apache Pekko) dans l'image `jvm`, beam dans `beam-java` (DirectRunner dans le
     pod, ou FlinkRunner sur le cluster standalone du run). Sans classe principale : `java -jar` (le
     Main-Class du manifeste, le cas d'un jar Spring Boot). Classe, propriétés, chemins et paramètres :
     un mot inerte chacun (`shq`, SEC-5). -->
<#assign jr = jvmRuntime>
#!/bin/bash
<#include "debug.sh.ftl">
<#include "jvm.prelude.sh.ftl">
<#-- ADR 0114, K1 (2026-11-23) : le client Hadoop du programme (son jar, ou Beam) lit sa méthode d'authentification dans le
     core-site.xml du CLASSPATH (UGI) et Beam son HADOOP_CONF_DIR : le dossier kerbérisé du run va aux deux, APRÈS les
     jars (un core-site.xml du jar de l'utilisateur l'emporte). Sans main_class_name, `java -jar` ignorerait le classpath :
     refusé au lancement (400, KerberosConnections#requireHadoopClient). -->
<#include "kerberos.hadoop.sh.ftl">
CP=${shq("/workspace/" + main_file.name)}
<#list (libraries![]) as library>
<#if library.name?? && library.name?ends_with(".jar")>
CP="$CP:"${shq("/workspace/" + library.name)}
</#if>
</#list>
<#if kerberos??>
CP="$CP:$GRAAL_HADOOP_CONF_DIR"
</#if>
<#if jobType == "beam">
CP="$CP:/opt/beam/lib/*"
<#if jr.runner == "FlinkRunner">
<#include "flink.wait.sh.ftl">
</#if>
</#if>
echo "Running ("${shq(jobType)}", ${jr.cpus?c} CPU, heap ${jr.heapMb?c}m)..."
java -Xmx${jr.heapMb?c}m -XX:ActiveProcessorCount=${jr.cpus?c} -Djava.io.tmpdir=/tmp/graal-tmp \
  <#list jr.properties as key, value>
  ${shq("-D" + key + "=" + value)} \
  </#list>
  <#if jr.mainClass?has_content>
  -cp "$CP" ${shq(jr.mainClass)} \
  <#else>
  -jar ${shq("/workspace/" + main_file.name)} \
  </#if>
  <#if jobType == "beam">
  ${shq("--runner=" + jr.runner)} \
  <#if jr.runner == "FlinkRunner">
  ${shq("--flinkMaster=" + jr.flinkMaster)} \
  --parallelism=${jr.parallelism?c} \
  <#else>
  --targetParallelism=${jr.parallelism?c} \
  </#if>
  </#if>
  <#list (job.parameters![]) + (run.parameters![]) as parameter>
  ${shq(parameter)} \
  </#list>
  ;
EXIT_CODE=$?
echo "Exit with status $EXIT_CODE"
exit $EXIT_CODE
