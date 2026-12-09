<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Le Service d'un magasin GÉRÉ (ADR 0120, KubernetesDataStoreSchedulerAdapter) : ClusterIP sur ses ports CLIENTS
     seulement (jamais les ports entre pairs), joint par graal-api et les runs du locataire sous `<service>.<namespace>.svc`,
     jamais par un Ingress. Possédé par le StatefulSet (ownerReference posée en Java). -->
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
