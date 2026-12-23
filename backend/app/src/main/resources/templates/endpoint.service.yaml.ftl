<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- The Service of an endpoint (ADR 0063): reached by graal-api only (NetworkPolicy of the endpoint,
     ingress from graal-api pods), never through an Ingress. Port 8443 = the Envoy guard. -->
---
apiVersion: v1
kind: Service
metadata:
  name: ${name}
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
    project_id: ${project.id}
    endpoint_id: ${endpoint.id}
    graal.systems/run-id: ${endpoint.id}
spec:
  selector:
    app: ${name}
  ports:
    - name: http
      protocol: TCP
      port: 8443
      targetPort: 8443
