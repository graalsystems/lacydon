<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- The EGRESS of a tenant's runs to ITS managed stream (KubernetesStreamSchedulerAdapter).
     The NetworkPolicy of each run (network-policies-run.yaml.ftl) only opens egress to the run itself,
     to DNS and to the platform: without this policy, no run would reach the stream. NetworkPolicies
     ADD UP: this one only adds, to the pods of the tenant's runs (`tenant_id` AND
     `graal.systems/run-id`, set by the templates), the ports of the stream towards the stream's pods.
     It only selects pods that ALREADY have a run policy (the `graal.systems/run-id` label):
     it does not move any pod from open egress to closed egress. Owned by the stream's
     Deployment (ownerReference set in Java), labels of the stream for cleanup. -->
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
