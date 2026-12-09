<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Lot L1 (ADR 0083, 2026-10-21) puis correctif DNS (ADR 0083 addendum, 2026-11-02).
     Une NetworkPolicy ne sait pas nommer un domaine : c'est une CiliumNetworkPolicy, et seulement
     avec le drapeau `graal.run.network-policy.cilium`. Sans le drapeau, une connexion `http` repond
     501 `run-egress/fqdn` (jamais un repli en /32 : les IP de CDN sont partagees).
     Depuis le correctif : avec le drapeau, cette policy est rendue pour TOUT run (FQDN ou non) et porte SEULE le
     DNS du run ; la NetworkPolicy du run n'ouvre alors plus le 53 (dnsInCilium). Raison : Cilium fait
     l'UNION des policies, une regle 53 sans L7 dans la NetworkPolicy laissait resoudre n'importe quel
     nom (canal d'exfiltration DNS, mesure sur dev le 2026-11-02).
     Regles :
       1. le DNS vers kube-dns, avec la regle L7 `dns` qui ne laisse resoudre QUE :
            - `matchName` EXACT : les FQDN du run (Cilium en a besoin pour apprendre les IP de `toFQDNs`) ;
            - `matchPattern` : les noms du cluster que le run joint reellement, par namespace
              (`*.<ns>.svc.<domaine>` et `*.*.<ns>.svc.<domaine>`, ns = namespace d'execution, plateforme,
              cibles des connexions `<svc>.<ns>.svc`) -- la zone du cluster est autoritaire dans CoreDNS,
              rien n'en sort vers l'amont ; plus les motifs configures (`dns-extra-patterns`) ;
       2. `toFQDNs` en `matchName` EXACT (jamais `matchPattern`), 443/TCP seul -- seulement s'il y a des FQDN.
     Jamais `toEntities`, `toCIDR`, ni ingress. Le cycle de vie est celui de la NetworkPolicy du run
     (amorce -> Job -> possedee), voir RunNetworkPolicies. -->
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
