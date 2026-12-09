<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Le Service d'un endpoint (ADR 0063) : joint par graal-api seulement (NetworkPolicy de l'endpoint,
     entrée depuis les pods de graal-api), jamais par un Ingress. Port 8443 = le garde Envoy. -->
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
