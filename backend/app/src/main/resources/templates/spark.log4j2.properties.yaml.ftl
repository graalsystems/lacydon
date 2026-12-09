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
<#-- La clé DOIT être log4j2.properties : job.yaml.ftl la monte par subPath. Nommée log4j.properties, le
     subPath visait une clé absente et le kubelet ne pouvait pas monter le fichier dans le conteneur. -->
  log4j2.properties: |-
<@indent count=4>
  <#include "spark.log4j2.properties.ftl">
</@indent>
