<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- The coordinator of a DEDICATED SQL engine (ADR 0100, lot 2): ClusterIP only, no Ingress (the legacy
     dwh.ingress.yaml.ftl is gone): graal-api, the tenant's runs and the tenant's member pods reach it in HTTPS on
     ${httpsPort?c}; ${httpPort?c} serves the nodes of THIS engine only (NetworkPolicy, shared secret). -->
apiVersion: v1
kind: Service
metadata:
  name: ${name}
  namespace: ${namespace}
  labels:
    tenant_id: "${tenant.id?json_string}"
    datawarehouse_id: "${dataWarehouse.id?json_string}"
    type: ${engine}
spec:
  type: ClusterIP
  selector:
    app: ${name}
    component: coordinator
  ports:
    - name: https
      protocol: TCP
      port: ${httpsPort?c}
      targetPort: https
    - name: http
      protocol: TCP
      port: ${httpPort?c}
      targetPort: http
