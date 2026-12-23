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
<#-- The Service of the workspace (ADR 0028): reached by graal-api only (NetworkPolicy of the workspace,
     ingress from the platform namespace), never through an Ingress. Port 8080, target = the tool's
     port. -->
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
