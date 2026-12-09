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
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata:
  name: egress-default
  namespace: ${namespace}
spec:
  podSelector: {}
  policyTypes:
  - Egress
  egress:
  - ports:
    - port: 53
      protocol: UDP
    - port: 53
      protocol: TCP
    to:
    - namespaceSelector: {}
  - ports:
    - port: ${apiserver.port?c}
      protocol: ${apiserver.protocol}
    to:
    - ipBlock:
        cidr: ${apiserver.ip}
  - ports:
    - port: 80
      protocol: TCP
    - port: 443
      protocol: TCP
    - port: 9093
      protocol: TCP
    to:
<#list platformIps as platformIp>
    - ipBlock:
        cidr: ${platformIp}/32
</#list>

