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
  <#-- Le programme est une DONNÉE : une chaîne YAML entre guillemets, échappée à la Java (`j_string` :
       guillemets, barres obliques inverses, caractères de contrôle), plus les trois sauts de ligne Unicode
       que YAML replierait (U+0085, U+2028, U+2029) ; jamais un bloc collé dans du shell ou du YAML brut.
       `json_string` ne convient pas : il écrit `<\/`, échappement inconnu de YAML. Sans lignes (projet SAS dont
       le programme principal vient de l'archive ou du dépôt), ni clé ni montage (job.yaml.ftl). -->
<#if (sasRun.inline)!true>
  program.sas: "<#list (job.options.lines![]) as line>${line?j_string?replace("\x2028", "\\u2028")?replace("\x2029", "\\u2029")?replace("\x0085", "\\u0085")}<#sep>\n</#sep></#list>\n"
</#if>
