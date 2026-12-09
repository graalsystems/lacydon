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
  name: ${key}-license
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
    datawarehouse_id: ${datawarehouse.id}
data:
  starburstdata.license: |-
    ${datawarehouse.options.licence}
