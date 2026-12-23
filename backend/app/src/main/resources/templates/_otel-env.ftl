<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%

 F9.8 (ADR 0053): the OpenTelemetry variables of the main container of a run pod (Job, continuous
 Deployment, Spark workers, YARN containers, Flink, endpoints, streams). The `otel` model is computed by
 RunTelemetry (OTEL_SERVICE_NAME, OTEL_RESOURCE_ATTRIBUTES, TRACEPARENT, exporter or `none`); a
 key set by the user in options.env is already removed from it and wins.

 Without an `otel` model (adapter built by hand): a service name and the exporters set to `none`,
 so that no SDK tries localhost:4317. TemplateComplianceTest requires OTEL_SERVICE_NAME in every
 run pod template.

 Usage: <#import "_otel-env.ftl" as otelenv> then, under `env:`, <@otelenv.env pad="            "/>
 (`pad` = the indentation of the items of the `env` list).
-->
<#macro env pad>
<#if otel?? && otel?has_content>
<#local values = otel>
<#else>
<#local values = {"OTEL_SERVICE_NAME": "graal-run", "OTEL_TRACES_EXPORTER": "none", "OTEL_METRICS_EXPORTER": "none", "OTEL_LOGS_EXPORTER": "none"}>
</#if>
<#list values?keys as key>
${pad}- name: "${key?json_string}"
${pad}  value: "${values[key]?json_string}"
</#list>
</#macro>
