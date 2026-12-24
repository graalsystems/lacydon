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
<#-- ADR 0019: ONE NetworkPolicy PER RUN in the shared execution namespace (graal-run).
     It selects the run's pods by `graal.systems/run-id` (set by job.yaml.ftl, pod.yaml.ftl and
     the CRD templates, never by the user: their `graal.systems/*` labels are discarded).
     Ingress: the pods of the SAME run, nothing else for a job run (continuous job included: it has had
     no Ingress since 2026-11-26, ADR 0018); a workspace, an endpoint or a stream add the
     platform to it (networkPolicy.ingressNamespace + ingressPodLabels). Egress: the same run, DNS, the
     platform (graal-api and Keycloak, namespace `graal`, listed ports) and the configured CIDRs (S3 / RGW).
     The `networkPolicy` model comes from RunNetworkPolicies#model; the ownerReference to the Job is set in
     Java, after its creation.
     ⚠️ NetworkPolicies ADD UP: as long as the namespace baseline allows
     intra-namespace traffic, this policy isolates nothing (ADR 0019, decision 2). -->
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: ${networkPolicy.name}
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
<#-- A workspace (ADR 0028) has neither job nor project: its id stands for `run.id`. -->
<#if job??>
    project_id: ${job.projectId}
    job_id: ${job.id}
    run_id: ${run.id}
<#elseif endpoint??>
<#-- A serving endpoint (ADR 0063): its id stands for `run.id`, as for a workspace. -->
    project_id: ${project.id}
    endpoint_id: ${run.id}
<#elseif stream??>
<#-- A managed stream (debts 53 and 57): its id stands for `run.id`, as for a workspace. -->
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
<#-- A workspace (ADR 0028): the graal-api pods only, not the whole namespace. -->
<#if ingressPodLabels?? && ingressPodLabels?has_content>
          podSelector:
            matchLabels:
<#list ingressPodLabels?keys as label>
              ${label}: ${ingressPodLabels[label]}
</#list>
</#if>
</#if>
<#-- A managed stream: the pods of the runs of the SAME tenant (labels set by the templates, never by
     the user; `graal.systems/run-id` excludes any pod that is not a graal run). -->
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
<#-- DNS. Without Cilium: kube-dns, 53, without L7 (a NetworkPolicy cannot filter a name). WITH Cilium
     (`networkPolicy.dnsInCilium`): NO rule here. Cilium takes the UNION of the policies: a port 53 rule
     without L7 opened here would let ANY name resolve despite the L7 `dns` rule of the run's
     CiliumNetworkPolicy, and DNS would be an exfiltration channel (measured on dev on 2026-11-02:
     example.org resolved from a run with an `http` connection). DNS then lives entirely in
     cilium-network-policy-run.yaml.ftl. -->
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
<#-- A cluster service (`<svc>.<ns>.svc`, project connection: ADR 0083): the namespace and the port,
     never an ipBlock (the IP of a Service is translated before the policy). The destination tenant
     consents through its ingress half. -->
<#list networkPolicy.namespaces![] as target>
    - to:
        - namespaceSelector:
            matchLabels:
              kubernetes.io/metadata.name: ${target.namespace}
<#if target.podLabels??>
          <#-- Lot KG1: the pods of the tenant's managed KDC only (labels set by the platform). -->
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
