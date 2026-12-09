<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Network of a DEDICATED SQL engine (ADR 0100, lot 2), rewritten from the legacy dwh.network-policies.yaml.ftl
     (which admitted the whole ingress-controller namespace). It selects every pod of the engine (app: ${name}).
     Ingress:
     - HTTPS ${httpsPort?c} (clients) from: the pods of graal-api (platform namespace + platformApiLabels, rendered only
       when those labels are set: an empty selector would open the whole platform namespace); the RUN pods of the
       tenant (graal.run.namespace + tenant_id, never from user labels), rendered only when the run namespace is not
       this one; the pods of the TENANT that carry the membership label of THIS engine (${clientLabel}: ${name});
     - HTTP ${httpPort?c} (internal exchanges, signed by the shared secret) from the pods of THIS engine only.
     Egress: the cluster DNS, and the pods of THIS engine on ${httpPort?c}. Nothing else, except (ADR 0104, lot 2, when the
     tenant's lake is wired) the graal-api pods (the Polaris relay) and the S3 endpoint (RGW) as an ipBlock /32 on its port.
     Owned by the coordinator Deployment (ownerReference set in Java), engine labels for the cleanup. -->
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: ${name}
  namespace: ${namespace}
  labels:
    tenant_id: "${tenant.id?json_string}"
    datawarehouse_id: "${dataWarehouse.id?json_string}"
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
          port: ${httpsPort?c}
    - from:
        - podSelector:
            matchLabels:
              app: ${name}
      ports:
        - protocol: TCP
          port: ${httpPort?c}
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
    - to:
        - podSelector:
            matchLabels:
              app: ${name}
      ports:
        - protocol: TCP
          port: ${httpPort?c}
<#-- ADR 0104, lot 2: the iceberg catalog goes through the graal-api RELAY (Polaris is never reached directly) and reads/writes
     the tables' files at the S3 endpoint (RGW), an ipBlock /32 on its port. The API pods are admitted only when their labels
     are set (an empty selector would open the whole platform namespace). Nothing else. -->
<#if iceberg?? && platformApiLabels?size gt 0>
    - to:
        - namespaceSelector:
            matchLabels:
              kubernetes.io/metadata.name: ${platformNamespace}
          podSelector:
            matchLabels:
<#list platformApiLabels?keys as key>
              ${key}: "${platformApiLabels[key]?json_string}"
</#list>
      ports:
        - protocol: TCP
          port: ${iceberg.apiPort?c}
</#if>
<#list (icebergEgress)![] as egress>
    - to:
        - ipBlock:
            cidr: ${egress.cidr}
      ports:
<#list egress.ports as port>
        - protocol: TCP
          port: ${port?c}
</#list>
</#list>
<#-- ADR 0106, lot H2c : le catalogue hive — le métastore, ses KDC (TCP), le namenode et les datanodes déclarés, chacun
     en /32 résolu au déploiement sur SON port. Rien d'autre. -->
<#list (hiveEgress)![] as egress>
    - to:
        - ipBlock:
            cidr: ${egress.cidr}
      ports:
<#list egress.ports as port>
        - protocol: TCP
          port: ${port?c}
</#list>
</#list>
