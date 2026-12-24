<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- The run's STANDALONE Flink cluster (ADR 0044, second step; FlinkClusterSpec, RunFlinkCluster):
     the scripts of the JobManager and the TaskManagers, rendered here and mounted by their Deployments. Created
     BEFORE the Job, like run.sh; deleted by name at the end of the run (RunEventWatcher). The rootfs is
     read-only: configuration copied, logs and io.tmp.dirs under /tmp. Each `-D` of
     the user is ONE inert word (`shq`, SEC-5); deployment keys are excluded
     (LocalRuntimeMode.flinkIgnored). -->
<#-- ADR 0114, lot K1, second part (2026-11-23): with a Kerberos ticket, each member (JobManager, each
     TaskManager) has its own ticket (kinit + krb5-renew pair of ITS pod, Deployment templates); its script writes
     the kerberized core-site.xml (kerberos.hadoop.sh.ftl: HADOOP_CONF_DIR, which Flink's Hadoop module reads) and
     Flink connects through the cache (security.kerberos.login.use-ticket-cache); Flink delegation tokens turned
     off: each pod has its ticket, no token goes from the JobManager to the TaskManagers (a user value takes
     precedence, -D placed before theirs). -->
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
