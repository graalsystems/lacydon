<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Réseau d'un magasin GÉRÉ (ADR 0120 §2). Deux règles d'entrée :
     1. les ports CLIENTS (${clientPorts?map(p -> p.port?c)?join(", ")}), depuis :
        - les pods de graal-api (namespace de la plateforme + platformApiLabels), rendus seulement si ces labels sont
          posés (un sélecteur vide ouvrirait tout le namespace de la plateforme) ;
        - les pods des RUNS du locataire (namespace des runs, label tenant_id posé par job.yaml.ftl, jamais par
          l'utilisateur), si ce namespace est connu et n'est pas celui-ci ;
        - les pods du LOCATAIRE qui portent le label d'appartenance de CE magasin (${clientLabel}: ${name}) ;
     2. les ports entre PAIRS (Raft, transport), depuis les seuls MEMBRES du magasin : app, tenant_id ET datastore_id
        (revue du 2026-11-14 : app seul se laissait imiter par un pod du namespace qui pose ce label ; les trois sont
        ceux du gabarit de pod du StatefulSet).
     Pour un moteur qui l'a posé (`externalClients`, Ecphoria) : un `from` de plus sur les MÊMES ports clients par client
     externe déclaré, namespace (label `kubernetes.io/metadata.name`) ET labels de pods ; une entrée sans labels de pods
     est refusée à la validation des options (un sélecteur vide ouvrirait tout le namespace), et ce gabarit n'en rend
     jamais sans. Pour un moteur dont les membres se parlent aussi sur le port client (`memberClientTraffic`, Ecphoria :
     un suiveur relaie l'écriture au chef), les membres y entrent et en sortent. Pour un fournisseur de vecteurs réseau
     (`embeddingEgressPort`, Ecphoria), une sortie sur ce seul port.
     Sortie : le DNS du cluster, et les ports entre pairs vers les membres (mêmes trois labels). Les NetworkPolicies s'additionnent : celle-ci
     ne retire rien aux autres pods. Possédée par le StatefulSet (ownerReference posée en Java). -->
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
