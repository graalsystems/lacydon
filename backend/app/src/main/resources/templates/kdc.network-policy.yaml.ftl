<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Network of the MANAGED KDC of a tenant (lot KG1). Ingress, on ${kdcPort?c} (TCP and UDP) only, from:
     - the RUN pods of the tenant in the run namespace (graal.run.namespace, ${runNamespace}) that carry tenant_id = the
       tenant (label set by job.yaml.ftl, never taken from user labels); rendered when that namespace is not this one;
     - the RUN pods of the tenant in THIS namespace (a run launched on this infrastructure): tenant_id = the tenant AND
       ${runLabel} present (set by the templates, a user label graal.systems/* is dropped) — without it, a run of the
       tenant would not reach its own KDC when the runs execute here;
     - the pods of the TENANT (tenant_id) that also carry ${clientLabel}: ${name}: not every pod of the namespace;
     - the pods of graal-api (platform namespace + platformApiLabels), rendered only when those labels are set: an empty
       selector would open the whole platform namespace.
     Egress: NONE (a KDC calls nobody; its clients resolve its Service, it resolves nothing).
     Owned by the Deployment (ownerReference set in Java), KDC labels for the cleanup. -->
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: ${name}
  namespace: ${namespace}
  labels:
    tenant_id: "${tenant.id?json_string}"
    kerberos_kdc_id: "${kdc.id?json_string}"
    app: ${name}
spec:
  podSelector:
    matchLabels:
      app: ${name}
  policyTypes:
    - Ingress
    - Egress
  ingress:
    - from:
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
            matchExpressions:
              - key: ${runLabel}
                operator: Exists
        - podSelector:
            matchLabels:
              tenant_id: "${tenant.id?json_string}"
              ${clientLabel}: ${name}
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
      ports:
        - protocol: TCP
          port: ${kdcPort?c}
        - protocol: UDP
          port: ${kdcPort?c}
  egress: []
