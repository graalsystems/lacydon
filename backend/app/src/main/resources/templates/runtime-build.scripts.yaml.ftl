<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%

 ADR 0097 — the ConfigMap of a runtime image build: the two scripts (fixed, without interpolation)
 and the pip requirements, `name==version` lines validated by the platform (RuntimeBuilds.validate).
-->
---
apiVersion: v1
kind: ConfigMap
metadata:
  name: ${key}-run-configmap
  namespace: ${namespace}
  labels:
    tenant_id: "${tenant.id?json_string}"
    project_id: "${job.projectId?json_string}"
    job_id: "${job.id?json_string}"
    run_id: "${run.id?json_string}"
data:
  requirements.txt: "${runtimeBuild.requirements?json_string}"
  install.sh: |-
<@indent count=4>
  <#include "runtime-build.install.sh.ftl">
</@indent>
  run.sh: |-
<@indent count=4>
  <#include "runtime-build.run.sh.ftl">
</@indent>
