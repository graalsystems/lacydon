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
kind: Service
apiVersion: v1
metadata:
  name: worker-p8s-${datawarehouse.id}
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
    datawarehouse_id: ${datawarehouse.id}
    role: prometheus-worker
spec:
  type: ClusterIP
  ports:
    - name: metrics
      protocol: TCP
      port: 8081
  selector:
    app: ${key}-worker
