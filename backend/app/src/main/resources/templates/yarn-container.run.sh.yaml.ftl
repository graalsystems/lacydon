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
  name: ${key}
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
    project_id: ${project}
    job_id: ${job}
    run_id: ${run}
data:
  run.sh: |-
<@indent count=4>
  <#include "yarn-container.run.sh.ftl">
</@indent>
