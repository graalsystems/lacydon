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
apiVersion: v1
kind: Service
metadata:
  name: postgres-${datawarehouse.id}
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
    datawarehouse_id: ${datawarehouse.id}
spec:
  selector:
    app: ${key}-postgres
  ports:
    - protocol : TCP
      port: 5432
      targetPort: 5432
      name: tcp
