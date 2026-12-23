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
<#-- C4: `jobType` is the JSON name (@JsonTypeName) of the job's options: spark, python,
     database-migration... Set by KubernetesJobSchedulerAdapter (TemplateTypes), it replaces the
     Java class name, which changed with the package without the compiler seeing it. -->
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
<#-- 2026-11-25: `backoffLimit`, `activeDeadlineSeconds` and `ttlSecondsAfterFinished` are fields of a Job, not
 of a
     Deployment (the apiserver ignored them). A continuous service runs until it is stopped through the API
     (PATCH of the run -> deletion of the Deployment by labels; its Secrets, its Service and its Ingress,
     owned by it, go with it). -->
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
