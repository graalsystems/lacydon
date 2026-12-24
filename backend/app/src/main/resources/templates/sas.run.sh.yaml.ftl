<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
---
apiVersion: v1
kind: ConfigMap
metadata:
  name: ${key}-run-configmap
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
    project_id: ${job.projectId}
    job_id: ${job.id}
    run_id: ${run.id}
data:
  run.sh: |-
<@indent count=4>
  <#include "sas.run.sh.ftl">
</@indent>
  <#-- The program is DATA: a quoted YAML string, escaped the Java way (`j_string`:
       quotes, backslashes, control characters), plus the three Unicode line breaks
       that YAML would fold (U+0085, U+2028, U+2029); never a block pasted into shell or raw YAML.
       `json_string` does not fit: it writes `<\/`, an escape unknown to YAML. Without lines (SAS project whose
       main program comes from the archive or the repository), neither key nor mount (job.yaml.ftl). -->
<#if (sasRun.inline)!true>
  program.sas: "<#list (job.options.lines![]) as line>${line?j_string?replace("\x2028", "\\u2028")?replace("\x2029", "\\u2029")?replace("\x0085", "\\u0085")}<#sep>\n</#sep></#list>\n"
</#if>
