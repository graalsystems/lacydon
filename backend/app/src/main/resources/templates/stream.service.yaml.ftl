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
<#-- The Service of a managed stream: ClusterIP, reached by the runs of the same tenant and by graal-api
     (NetworkPolicy of the stream), never through an Ingress. Its name is the one the engine advertises
     (advertised listener / advertised address): a client that follows the broker's redirect comes back here. -->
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
