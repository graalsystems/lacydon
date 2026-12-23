<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Generic JVM pod (registry §0, lot L04; JvmRuntimeMode): spring-batch, spring-cloud-data-flow and
     akka-data-pipeline (Apache Pekko) in the `jvm` image, beam in `beam-java` (DirectRunner in the
     pod, or FlinkRunner on the run's standalone cluster). Without a main class: `java -jar` (the
     manifest Main-Class, the case of a Spring Boot jar). Class, properties, paths and parameters:
     one inert word each (`shq`, SEC-5). -->
<#assign jr = jvmRuntime>
#!/bin/bash
<#include "debug.sh.ftl">
<#include "jvm.prelude.sh.ftl">
<#-- ADR 0114, K1 (2026-11-23): the program's Hadoop client (its jar, or Beam) reads its authentication method from the
     core-site.xml of the CLASSPATH (UGI), and Beam from its HADOOP_CONF_DIR: the run's kerberized directory goes to
     both, AFTER the jars (a core-site.xml in the user's jar takes precedence). Without main_class_name, `java -jar`
     would ignore the classpath: rejected at launch (400, KerberosConnections#requireHadoopClient). -->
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
