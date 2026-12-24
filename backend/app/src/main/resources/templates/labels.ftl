<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%

 Functions for the labels, selectors and variables supplied by the USER (metadata.labels,
 affinity, toleration, env of a job or a warehouse).

 Two risks, measured on 2026-10-20 (ADR 0083, lot L0):

 - a KEY with the same name as a platform label (`tenant_id`, `run_id`, `pod_type`...) follows the platform's
   label in the same block: SnakeYAML and the apiserver keep the LAST one, and
   both `RunEventWatcher` and `ResourceUsageSampler` then attributed the pod to another tenant;
 - a VALUE (or a key) containing a line break injects YAML: a `serviceAccountName`,
   an `automountServiceAccountToken`, a `graal.systems/run-id` label that picks its NetworkPolicy.

 `isUserLabel` discards reserved keys from `labels` only (a nodeSelector or a toleration on
 `graal.systems/pool` is an intended placement); `text` renders a scalar value without locale
 formatting (`?c`), to be then passed through `?json_string` between quotes. The API already rejects these
 keys and values (400): these functions protect rows written earlier, and any path that
 would bypass validation.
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
