<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- The Service of a MANAGED data store (ADR 0120, KubernetesDataStoreSchedulerAdapter): ClusterIP on its
 CLIENT ports
     only (never the peer ports), reached by graal-api and the tenant's runs as `<service>.<namespace>.svc`,
     never through an Ingress. Owned by the StatefulSet (ownerReference set in Java). -->
---
apiVersion: v1
kind: Service
metadata:
  name: ${name}
  namespace: ${namespace}
  labels:
    tenant_id: "${tenant.id?json_string}"
    datastore_id: ${dataStore.id}
    engine: ${engine}
spec:
  type: ClusterIP
  selector:
    app: ${name}
  ports:
<#list clientPorts as p>
    - name: ${p.name}
      protocol: TCP
      port: ${p.port?c}
      targetPort: ${p.port?c}
</#list>
