<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- The Service of a MANAGED warehouse (ADR 0100): ClusterIP, reached by graal-api and the namespace's pods as
     `<service>.<namespace>.svc`, never through an Ingress. -->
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
