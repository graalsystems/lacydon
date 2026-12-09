<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%

 Fonctions des labels, selecteurs et variables fournis par l'UTILISATEUR (metadata.labels,
 affinity, toleration, env d'un job ou d'un entrepot).

 Deux risques, mesures le 2026-10-20 (ADR 0083, lot L0) :

 - une CLE homonyme d'un label de la plateforme (`tenant_id`, `run_id`, `pod_type`...) suit le label
   de la plateforme dans le meme bloc : SnakeYAML et l'apiserver gardent la DERNIERE, et
   `RunEventWatcher` comme `ResourceUsageSampler` attribuaient alors le pod a un autre locataire ;
 - une VALEUR (ou une cle) qui contient un saut de ligne injecte du YAML : un `serviceAccountName`,
   un `automountServiceAccountToken`, un label `graal.systems/run-id` qui choisit sa NetworkPolicy.

 `isUserLabel` ecarte les cles reservees des seuls `labels` (un nodeSelector ou une tolerance sur
 `graal.systems/pool` est un placement voulu) ; `text` rend une valeur scalaire sans le formatage de la
 locale (`?c`), a passer ensuite par `?json_string` entre guillemets. L'API refuse deja ces cles et
 ces valeurs (400) : ces fonctions protegent les lignes ecrites avant, et tout chemin qui
 contournerait la validation.
-->
<#function isUserLabel key>
  <#local k = key?lower_case>
  <#if ["tenant_id", "project_id", "job_id", "run_id", "pod_type", "type", "instance_type", "app", "datawarehouse_id"]?seq_contains(k)>
    <#return false>
  </#if>
  <#return !(k?starts_with("graal.systems/") || k?contains("kubernetes.io/") || k?contains("k8s.io/"))>
</#function>
<#function text v>
  <#if v?is_string>
    <#return v>
  <#elseif v?is_number || v?is_boolean>
    <#return v?c>
  </#if>
  <#return "">
</#function>
