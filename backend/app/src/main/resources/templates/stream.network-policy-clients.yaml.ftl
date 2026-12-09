<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- La SORTIE des runs d'un locataire vers SON flux géré (KubernetesStreamSchedulerAdapter).
     La NetworkPolicy de chaque run (network-policies-run.yaml.ftl) n'ouvre l'egress qu'au run lui-même,
     au DNS et à la plateforme : sans cette policy, aucun run n'atteindrait le flux. Les NetworkPolicy
     s'ADDITIONNENT : celle-ci n'ajoute, aux pods des runs du locataire (`tenant_id` ET
     `graal.systems/run-id`, posés par les gabarits), que les ports du flux vers les pods du flux.
     Elle ne choisit que des pods qui ont DÉJÀ une policy de run (le label `graal.systems/run-id`) :
     elle ne fait passer aucun pod d'un egress ouvert à un egress fermé. Possédée par le Deployment du
     flux (ownerReference posée en Java), labels du flux pour le ménage. -->
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: ${name}-clients
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
    stream_id: ${stream.id}
    graal.systems/run-id: ${stream.id}
spec:
  podSelector:
    matchLabels:
      tenant_id: ${tenant.id}
    matchExpressions:
      - key: graal.systems/run-id
        operator: Exists
  policyTypes:
    - Egress
  egress:
    - to:
        - podSelector:
            matchLabels:
              graal.systems/run-id: ${stream.id}
      ports:
<#list ports as port>
        - protocol: TCP
          port: ${port?c}
</#list>
