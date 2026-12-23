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
---
apiVersion: v1
kind: ConfigMap
metadata:
  name: ${key}-log4j2-configmap
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
    project_id: ${job.projectId}
    job_id: ${job.id}
    run_id: ${run.id}
data:
<#-- The key MUST be log4j2.properties: job.yaml.ftl mounts it by subPath. Named log4j.properties, the
     subPath targeted a missing key and the kubelet could not mount the file into the container. -->
  log4j2.properties: |-
<@indent count=4>
  <#include "spark.log4j2.properties.ftl">
</@indent>
