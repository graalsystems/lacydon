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
<#-- C4 : `jobType` est le nom JSON (@JsonTypeName) des options du job : spark, python,
     database-migration... Pose par KubernetesJobSchedulerAdapter (TemplateTypes), il remplace le
     nom de classe Java, qui changeait avec le paquet sans que le compilateur le voie. -->
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: ${key}-continuous-job
  namespace: ${namespace}
  labels:
    instance_type: "${job.options.instanceType?json_string}"
    tenant_id: "${tenant.id?json_string}"
    project_id: "${job.projectId?json_string}"
    job_id: "${job.id?json_string}"
    run_id: "${run.id?json_string}"
<#if jobType == "docker">
    type: docker
</#if>
<#-- 2026-11-25 : `backoffLimit`, `activeDeadlineSeconds` et `ttlSecondsAfterFinished` sont des champs d'un Job, pas d'un
     Deployment (l'apiserver les ignorait). Un service continu tourne jusqu'à son arrêt par l'API (PATCH du run ->
     suppression du Deployment par labels ; ses Secrets, son Service et son Ingress, possédés par lui, partent avec). -->
spec:
  replicas: 1
  revisionHistoryLimit: 1
  selector:
    matchLabels:
      tenant_id: "${tenant.id?json_string}"
      project_id: "${job.projectId?json_string}"
      job_id: "${job.id?json_string}"
      run_id: "${run.id?json_string}"
      app: "${key?json_string}-continuous-job"
  template:
<@indent count=4>
  <#include "pod.yaml.ftl">
</@indent>
