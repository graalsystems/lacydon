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
<#-- Le Service de l'espace (ADR 0028) : joint par graal-api seulement (NetworkPolicy de l'espace,
     entrée depuis le namespace de la plateforme), jamais par un Ingress. Port 8080, cible = le port
     de l'outil. -->
---
apiVersion: v1
kind: Service
metadata:
  name: ${name}
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
    workspace_id: ${workspace.id}
    type: ${workspace.type}
    graal.systems/run-id: ${workspace.id}
spec:
  selector:
    app: ${name}
  ports:
    - name: http
      protocol: TCP
      port: 8080
      targetPort: ${toolPort?c}
