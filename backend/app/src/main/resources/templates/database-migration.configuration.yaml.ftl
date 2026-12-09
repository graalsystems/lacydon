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
  name: ${key}-liquibase-configmap
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
    project_id: ${job.projectId}
    job_id: ${job.id}
    run_id: ${run.id}
data:
  liquibase.properties: |-
<@indent count=4>
  <#include "database-migration.liquibase.properties.ftl">
</@indent>
<#--  changelog.csv: |--->
<#--<@indent count=4>-->
<#--  <#include "database-migration.changelog.csv.ftl">-->
<#--</@indent>-->
