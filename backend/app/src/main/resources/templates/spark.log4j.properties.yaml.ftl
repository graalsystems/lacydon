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
  name: ${key}-log4j-configmap
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
    project_id: ${job.projectId}
    job_id: ${job.id}
    run_id: ${run.id}
data:
  log4j.properties: |-
<@indent count=4>
  <#include "spark.log4j.properties.ftl">
</@indent>
