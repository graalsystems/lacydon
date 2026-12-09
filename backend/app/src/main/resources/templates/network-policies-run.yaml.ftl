<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- ADR 0019 : UNE NetworkPolicy PAR RUN dans le namespace d'execution partage (graal-run).
     Elle choisit les pods du run par `graal.systems/run-id` (pose par job.yaml.ftl, pod.yaml.ftl et
     les gabarits des CRD, jamais par l'utilisateur : ses labels `graal.systems/*` sont ecartes).
     Ingress : les pods du MEME run, rien d'autre pour un run de job (job continu compris : il n'a plus
     d'Ingress depuis le 2026-11-26, ADR 0018) ; un espace, un endpoint ou un flux y ajoutent la
     plateforme (networkPolicy.ingressNamespace + ingressPodLabels). Egress : le meme run, le DNS, la plateforme (graal-api et Keycloak,
     namespace `graal`, ports cites) et les CIDR configures (S3 / RGW). Le modele `networkPolicy` vient
     de RunNetworkPolicies#model ; l'ownerReference vers le Job est posee en Java, apres sa creation.
     ⚠️ Les NetworkPolicy s'ADDITIONNENT : tant que la baseline du namespace autorise
     l'intra-namespace, cette policy n'isole rien (ADR 0019, decision 2). -->
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: ${networkPolicy.name}
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
<#-- Un espace de travail (ADR 0028) n'a ni job ni projet : son id tient lieu de `run.id`. -->
<#if job??>
    project_id: ${job.projectId}
    job_id: ${job.id}
    run_id: ${run.id}
<#elseif endpoint??>
<#-- Un endpoint de serving (ADR 0063) : son id tient lieu de `run.id`, comme un espace. -->
    project_id: ${project.id}
    endpoint_id: ${run.id}
<#elseif stream??>
<#-- Un flux géré (dettes 53 et 57) : son id tient lieu de `run.id`, comme un espace. -->
    stream_id: ${run.id}
<#else>
    workspace_id: ${run.id}
</#if>
    graal.systems/run-id: ${run.id}
spec:
  podSelector:
    matchLabels:
      graal.systems/run-id: ${run.id}
  policyTypes:
    - Ingress
    - Egress
  ingress:
    - from:
        - podSelector:
            matchLabels:
              graal.systems/run-id: ${run.id}
<#if networkPolicy.ingressNamespace?has_content>
        - namespaceSelector:
            matchLabels:
              kubernetes.io/metadata.name: ${networkPolicy.ingressNamespace}
<#-- Un espace de travail (ADR 0028) : les seuls pods de graal-api, pas tout le namespace. -->
<#if ingressPodLabels?? && ingressPodLabels?has_content>
          podSelector:
            matchLabels:
<#list ingressPodLabels?keys as label>
              ${label}: ${ingressPodLabels[label]}
</#list>
</#if>
</#if>
<#-- Un flux géré : les pods des runs du MÊME locataire (labels posés par les gabarits, jamais par
     l'utilisateur ; `graal.systems/run-id` exclut tout pod qui n'est pas un run de graal). -->
<#if ingressTenantRuns?? && ingressTenantRuns?has_content>
        - podSelector:
            matchLabels:
              tenant_id: ${ingressTenantRuns}
            matchExpressions:
              - key: graal.systems/run-id
                operator: Exists
</#if>
  egress:
    - to:
        - podSelector:
            matchLabels:
              graal.systems/run-id: ${run.id}
<#-- DNS. Sans Cilium : kube-dns, 53, sans L7 (une NetworkPolicy ne sait pas filtrer un nom). AVEC Cilium
     (`networkPolicy.dnsInCilium`) : AUCUNE regle ici. Cilium fait l'UNION des policies : une regle 53 sans L7
     ouverte ici laisserait resoudre TOUT nom malgre la regle `dns` L7 de la CiliumNetworkPolicy du run, et
     le DNS serait un canal d'exfiltration (mesure sur dev le 2026-11-02 : example.org resolu depuis un run
     a connexion `http`). Le DNS vit alors entierement dans cilium-network-policy-run.yaml.ftl. -->
<#if !(networkPolicy.dnsInCilium!false)>
    - to:
        - namespaceSelector:
            matchLabels:
              kubernetes.io/metadata.name: ${networkPolicy.dnsNamespace}
          podSelector:
            matchLabels:
              k8s-app: kube-dns
      ports:
        - protocol: UDP
          port: 53
        - protocol: TCP
          port: 53
</#if>
<#if networkPolicy.platformNamespace?has_content && networkPolicy.platformPorts?has_content>
    - to:
        - namespaceSelector:
            matchLabels:
              kubernetes.io/metadata.name: ${networkPolicy.platformNamespace}
      ports:
<#list networkPolicy.platformPorts as port>
        - protocol: TCP
          port: ${port?c}
</#list>
</#if>
<#-- Un service du cluster (`<svc>.<ns>.svc`, connexion du projet : ADR 0083) : le namespace et le port,
     jamais un ipBlock (l'IP d'un Service est traduite avant la politique). Le locataire destinataire
     consent par sa moitie d'ingress. -->
<#list networkPolicy.namespaces![] as target>
    - to:
        - namespaceSelector:
            matchLabels:
              kubernetes.io/metadata.name: ${target.namespace}
<#if target.podLabels??>
          <#-- Lot KG1 : les seuls pods du KDC géré du locataire (labels posés par la plateforme). -->
          podSelector:
            matchLabels:
<#list target.podLabels?keys as key>
              ${key}: "${target.podLabels[key]?json_string}"
</#list>
</#if>
      ports:
<#list target.ports as port>
        - protocol: TCP
          port: ${port?c}
</#list>
</#list>
<#list networkPolicy.cidrs as egress>
    - to:
        - ipBlock:
            cidr: ${egress.cidr}
      ports:
<#list egress.ports as port>
        - protocol: TCP
          port: ${port?c}
</#list>
</#list>
