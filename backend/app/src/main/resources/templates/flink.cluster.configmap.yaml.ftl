<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Le cluster Flink STANDALONE du run (ADR 0044, seconde étape ; FlinkClusterSpec, RunFlinkCluster) :
     les scripts du JobManager et des TaskManagers, rendus ici et montés par leurs Deployments. Créée
     AVANT le Job, comme run.sh ; supprimée par nom à la fin du run (RunEventWatcher). Le rootfs est en
     lecture seule : configuration copiée, journaux et io.tmp.dirs sous /tmp. Chaque `-D` de
     l'utilisateur est UN mot inerte (`shq`, SEC-5) ; les clés de déploiement sont écartées
     (LocalRuntimeMode.flinkIgnored). -->
<#-- ADR 0114, lot K1, seconde partie (2026-11-23) : avec un ticket Kerberos, chaque membre (JobManager, chaque
     TaskManager) a son propre ticket (paire kinit + krb5-renew de SON pod, gabarits des Deployments) ; son script écrit
     le core-site.xml kerbérisé (kerberos.hadoop.sh.ftl : HADOOP_CONF_DIR, que le module Hadoop de Flink lit) et Flink se
     connecte par le cache (security.kerberos.login.use-ticket-cache) ; jetons de délégation de Flink coupés : chaque
     pod a son ticket, aucun jeton ne passe du JobManager aux TaskManagers (une valeur de l'utilisateur l'emporte, -D
     posé avant les siens). -->
<#assign fc = flinkCluster>
<#macro krb5Flags>
<#if kerberos?? && runCredentialsSecret??>
      -D security.kerberos.login.use-ticket-cache=true \
      -D security.delegation.tokens.enabled=false \
</#if>
</#macro>
---
apiVersion: v1
kind: ConfigMap
metadata:
  name: ${key}-flink-configmap
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
    project_id: ${job.projectId}
    job_id: ${job.id}
    run_id: ${run.id}
data:
  jobmanager.sh: |-
    #!/bin/bash
    export HOME=/tmp/graal-home
    mkdir -p "$HOME" /tmp/flink-conf /tmp/flink-log /tmp/flink-tmp
    cp -r /opt/flink/conf/. /tmp/flink-conf/
    export FLINK_CONF_DIR=/tmp/flink-conf FLINK_LOG_DIR=/tmp/flink-log
<#if kerberos?? && runCredentialsSecret??>
<@indent count=4>
<#include "kerberos.hadoop.sh.ftl">
</@indent>
</#if>
    echo "JobManager du run ${run.id} (${fc.jobManager.processMb?c}m, service ${fc.service})"
    exec /opt/flink/bin/jobmanager.sh start-foreground \
      -D jobmanager.rpc.address=${fc.service} \
      -D jobmanager.rpc.port=${fc.rpcPort?c} \
      -D blob.server.port=${fc.blobPort?c} \
      -D rest.port=${fc.restPort?c} \
      -D jobmanager.memory.process.size=${fc.jobManager.processMb?c}m \
      -D io.tmp.dirs=/tmp/flink-tmp \
      -D parallelism.default=${fc.parallelism?c} \
<@krb5Flags/>
      <#list fc.conf as key, value>
      -D ${shq(key + "=" + value)} \
      </#list>
      -D web.submit.enable=true
  taskmanager.sh: |-
    #!/bin/bash
    export HOME=/tmp/graal-home
    mkdir -p "$HOME" /tmp/flink-conf /tmp/flink-log /tmp/flink-tmp
    cp -r /opt/flink/conf/. /tmp/flink-conf/
    export FLINK_CONF_DIR=/tmp/flink-conf FLINK_LOG_DIR=/tmp/flink-log
<#if kerberos?? && runCredentialsSecret??>
<@indent count=4>
<#include "kerberos.hadoop.sh.ftl">
</@indent>
</#if>
    echo "TaskManager du run ${run.id} (${fc.taskManager.slots?c} slot(s), ${fc.taskManager.processMb?c}m)"
    exec /opt/flink/bin/taskmanager.sh start-foreground \
      -D jobmanager.rpc.address=${fc.service} \
      -D jobmanager.rpc.port=${fc.rpcPort?c} \
      -D taskmanager.host=$POD_IP \
      -D taskmanager.numberOfTaskSlots=${fc.taskManager.slots?c} \
      -D taskmanager.memory.process.size=${fc.taskManager.processMb?c}m \
<@krb5Flags/>
      <#list fc.conf as key, value>
      -D ${shq(key + "=" + value)} \
      </#list>
      -D io.tmp.dirs=/tmp/flink-tmp
