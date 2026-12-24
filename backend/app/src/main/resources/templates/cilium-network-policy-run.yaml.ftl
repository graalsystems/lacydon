<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Lot L1 (ADR 0083, 2026-10-21) then DNS fix (ADR 0083 addendum, 2026-11-02).
     A NetworkPolicy cannot name a domain: it takes a CiliumNetworkPolicy, and only
     with the `graal.run.network-policy.cilium` flag. Without the flag, an `http` connection answers
     501 `run-egress/fqdn` (never a fallback to /32: CDN IPs are shared).
     Since the fix: with the flag, this policy is rendered for EVERY run (FQDN or not) and ALONE carries the
     run's DNS; the run's NetworkPolicy then no longer opens port 53 (dnsInCilium). Reason: Cilium takes
     the UNION of policies, a port 53 rule without L7 in the NetworkPolicy let any name
     be resolved (DNS exfiltration channel, measured on dev on 2026-11-02).
     Rules:
       1. DNS to kube-dns, with the L7 `dns` rule that only lets resolve:
            - EXACT `matchName`: the run's FQDNs (Cilium needs this to learn the IPs of `toFQDNs`);
            - `matchPattern`: the cluster names that the run actually reaches, by namespace
              (`*.<ns>.svc.<domain>` and `*.*.<ns>.svc.<domain>`, ns = execution namespace, platform,
              `<svc>.<ns>.svc` connection targets) -- the cluster zone is authoritative in CoreDNS,
              nothing leaves it upstream; plus the configured patterns (`dns-extra-patterns`);
       2. `toFQDNs` as EXACT `matchName` (never `matchPattern`), 443/TCP only -- only if there are FQDNs.
     Never `toEntities`, `toCIDR`, or ingress. The life cycle is that of the run's NetworkPolicy
     (seed -> Job -> owned), see RunNetworkPolicies. -->
apiVersion: cilium.io/v2
kind: CiliumNetworkPolicy
metadata:
  name: ${networkPolicy.ciliumName}
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
    graal.systems/run-id: ${run.id}
spec:
  endpointSelector:
    matchLabels:
      graal.systems/run-id: ${run.id}
  egress:
    - toEndpoints:
        - matchLabels:
            io.kubernetes.pod.namespace: ${networkPolicy.dnsNamespace}
            k8s-app: kube-dns
      toPorts:
        - ports:
            - port: "53"
              protocol: ANY
          rules:
            dns:
<#list networkPolicy.fqdns as fqdn>
              - matchName: ${fqdn?json_string}
</#list>
<#list networkPolicy.dnsPatterns![] as pattern>
              - matchPattern: "${pattern?json_string}"
</#list>
<#if networkPolicy.fqdns?has_content>
    - toFQDNs:
<#list networkPolicy.fqdns as fqdn>
        - matchName: ${fqdn?json_string}
</#list>
      toPorts:
        - ports:
            - port: "443"
              protocol: TCP
</#if>
