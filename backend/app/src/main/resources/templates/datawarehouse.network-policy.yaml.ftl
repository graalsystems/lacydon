<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Network of a MANAGED warehouse (ADR 0100). Ingress, on the database port only, from:
     - the pods of graal-api (platform namespace + platformApiLabels). Rendered only when those labels are set:
       an empty selector would open the whole platform namespace;
     - the RUN pods of the tenant: the pods of the run namespace (graal.run.namespace, ${runNamespace}) that carry
       tenant_id = the tenant of the warehouse (label set by job.yaml.ftl, never taken from user labels). The
       runs of the tenant (dlt, dbt, migrations) execute there, not in this namespace. Rendered only when the run
       namespace is known and is not this namespace;
     - the pods of the TENANT (tenant_id label) that also carry the membership label of THIS warehouse
       (${clientLabel}: ${name}): not every pod of the namespace.
     Egress: the cluster DNS only (a database pod calls nobody else).
     NetworkPolicies add up: this one removes nothing for the other pods. Owned by the StatefulSet
     (ownerReference set in Java), warehouse labels for the cleanup. -->
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: ${name}
  namespace: ${namespace}
  labels:
    tenant_id: "${tenant.id?json_string}"
    datawarehouse_id: ${dataWarehouse.id}
    type: ${engine}
spec:
  podSelector:
    matchLabels:
      app: ${name}
  policyTypes:
    - Ingress
    - Egress
  ingress:
    - from:
<#if platformApiLabels?size gt 0>
        - namespaceSelector:
            matchLabels:
              kubernetes.io/metadata.name: ${platformNamespace}
          podSelector:
            matchLabels:
<#list platformApiLabels?keys as key>
              ${key}: "${platformApiLabels[key]?json_string}"
</#list>
</#if>
<#if runNamespace?has_content && runNamespace != namespace>
        - namespaceSelector:
            matchLabels:
              kubernetes.io/metadata.name: ${runNamespace}
          podSelector:
            matchLabels:
              tenant_id: "${tenant.id?json_string}"
</#if>
        - podSelector:
            matchLabels:
              tenant_id: "${tenant.id?json_string}"
              ${clientLabel}: ${name}
      ports:
        - protocol: TCP
          port: ${port?c}
  egress:
    - to:
        - namespaceSelector:
            matchLabels:
              kubernetes.io/metadata.name: ${dnsNamespace}
      ports:
        - protocol: UDP
          port: 53
        - protocol: TCP
          port: 53
