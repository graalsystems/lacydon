<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%

 F9.8 (ADR 0053) : les variables OpenTelemetry du conteneur principal d'un pod de run (Job, Deployment
 continu, workers Spark, conteneurs YARN, Flink, endpoints, flux). Le modèle `otel` est calculé par
 RunTelemetry (OTEL_SERVICE_NAME, OTEL_RESOURCE_ATTRIBUTES, TRACEPARENT, exportateur ou `none`) ; une
 clé posée par l'utilisateur dans options.env en est déjà retirée et gagne.

 Sans modèle `otel` (adaptateur construit à la main) : un nom de service et les exportateurs à `none`,
 pour qu'aucun SDK ne tente localhost:4317. TemplateComplianceTest exige OTEL_SERVICE_NAME dans chaque
 gabarit de pod de run.

 Usage : <#import "_otel-env.ftl" as otelenv> puis, sous `env:`, <@otelenv.env pad="            "/>
 (`pad` = l'indentation des éléments de la liste `env`).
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
