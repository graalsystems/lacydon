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
<#-- Le Service d'un flux géré : ClusterIP, joint par les runs du même locataire et par graal-api
     (NetworkPolicy du flux), jamais par un Ingress. Son nom est celui qu'annonce le moteur
     (advertised listener / advertised address) : un client qui suit la redirection du broker revient ici. -->
---
apiVersion: v1
kind: Service
metadata:
  name: ${name}
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
    stream_id: ${stream.id}
    type: ${engine}
    graal.systems/run-id: ${stream.id}
spec:
  type: ClusterIP
  selector:
    app: ${name}
  ports:
<#if engine == 'kafka'>
    - name: kafka
      protocol: TCP
      port: ${ports[0]?c}
      targetPort: ${ports[0]?c}
<#else>
    - name: pulsar
      protocol: TCP
      port: ${ports[0]?c}
      targetPort: ${ports[0]?c}
    - name: http
      protocol: TCP
      port: ${ports[1]?c}
      targetPort: ${ports[1]?c}
</#if>
