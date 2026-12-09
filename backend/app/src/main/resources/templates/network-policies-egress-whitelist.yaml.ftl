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
  name: egress-whitelist
  namespace: ${namespace}
spec:
  podSelector: {}
  policyTypes:
  - Egress
<#list firewallRules>
  egress:
 <#items as rule>
  - to:
    - ipBlock:
        cidr: ${rule.target}
      <#list rule.getPortList()>
    ports:
       <#items as port>
    - port: ${port}
      protocol: TCP
    - port: ${port}
      protocol: UDP
       </#items>
      <#else>
    ports: []
      </#list>
 </#items>
<#else>
  egress: []
</#list>
