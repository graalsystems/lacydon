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
---
apiVersion: v1
kind: ConfigMap
metadata:
  name: ${key}-coordinator-p8s
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
    datawarehouse_id: ${datawarehouse.id}
data:
  prometheus.yaml: |
    rules:
      - attrNameSnakeCase: true
        name: $1
        pattern: trino.execution<name=QueryManager><>(running_queries|queued_queries)
        type: GAUGE
      - name: failed_queries
        pattern: trino.execution<name=QueryManager><>FailedQueries\.TotalCount
        type: COUNTER

