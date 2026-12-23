<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Network of a MANAGED data store (ADR 0120 §2). Two ingress rules:
     1. the CLIENT ports (${clientPorts?map(p -> p.port?c)?join(", ")}), from:
        - the graal-api pods (platform namespace + platformApiLabels), rendered only if these labels are
          set (an empty selector would open the whole platform namespace);
        - the pods of the tenant's RUNS (run namespace, tenant_id label set by job.yaml.ftl, never by
          the user), if this namespace is known and is not this one;
       - the TENANT's pods that carry the membership label of THIS data store (${clientLabel}: ${name});
    2. the ports between PEERS (Raft, transport), from the data store's MEMBERS only: app, tenant_id AND
       datastore_id
        (review of 2026-11-14: app alone could be imitated by a pod of the namespace that sets this label;
        the three are those of the StatefulSet's pod template).
    For an engine that set it (`externalClients`, Ecphoria): one more `from` on the SAME client ports per
    declared external client, namespace (label `kubernetes.io/metadata.name`) AND pod labels; an entry
    without pod labels is refused at options validation (an empty selector would open the whole namespace),
    and this template never renders one without. For an engine whose members also talk to each other on the
    client port (`memberClientTraffic`, Ecphoria: a follower forwards the write to the leader), members get
    in and out through it. For a network vector provider (`embeddingEgressPort`, Ecphoria), egress on this
    port only.
    Egress: cluster DNS, and the peer ports to the members (same three labels). NetworkPolicies add up: this
    one removes nothing from the other pods. Owned by the StatefulSet (ownerReference set in Java). -->
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: ${name}
  namespace: ${namespace}
  labels:
    tenant_id: "${tenant.id?json_string}"
    datastore_id: ${dataStore.id}
    engine: ${engine}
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
<#if memberClientTraffic!false>
        - podSelector:
            matchLabels:
              app: ${name}
              tenant_id: "${tenant.id?json_string}"
              datastore_id: ${dataStore.id}
</#if>
<#list externalClients![] as client>
<#if client.podLabels?has_content>
        - namespaceSelector:
            matchLabels:
              kubernetes.io/metadata.name: "${client.namespace?json_string}"
          podSelector:
            matchLabels:
<#list client.podLabels?keys as key>
              "${key?json_string}": "${client.podLabels[key]?json_string}"
</#list>
</#if>
</#list>
      ports:
<#list clientPorts as p>
        - protocol: TCP
          port: ${p.port?c}
</#list>
<#if peerPorts?size gt 0>
    - from:
        - podSelector:
            matchLabels:
              app: ${name}
              tenant_id: "${tenant.id?json_string}"
              datastore_id: ${dataStore.id}
      ports:
<#list peerPorts as p>
        - protocol: TCP
          port: ${p.port?c}
</#list>
</#if>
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
<#if memberClientTraffic!false>
    - to:
        - podSelector:
            matchLabels:
              app: ${name}
              tenant_id: "${tenant.id?json_string}"
              datastore_id: ${dataStore.id}
      ports:
<#list clientPorts as p>
        - protocol: TCP
          port: ${p.port?c}
</#list>
</#if>
<#if embeddingEgressPort??>
    - ports:
        - protocol: TCP
          port: ${embeddingEgressPort?c}
</#if>
<#if peerPorts?size gt 0>
    - to:
        - podSelector:
            matchLabels:
              app: ${name}
              tenant_id: "${tenant.id?json_string}"
              datastore_id: ${dataStore.id}
      ports:
<#list peerPorts as p>
        - protocol: TCP
          port: ${p.port?c}
</#list>
</#if>
