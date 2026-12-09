<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Le Service d'un entrepôt GÉRÉ (ADR 0100) : ClusterIP, joint par graal-api et les pods du namespace sous
     `<service>.<namespace>.svc`, jamais par un Ingress. -->
---
apiVersion: v1
kind: Service
metadata:
  name: ${name}
  namespace: ${namespace}
  labels:
    tenant_id: "${tenant.id?json_string}"
    datawarehouse_id: ${dataWarehouse.id}
    type: ${engine}
spec:
  type: ClusterIP
  selector:
    app: ${name}
  ports:
    - name: db
      protocol: TCP
      port: ${port?c}
      targetPort: ${port?c}
