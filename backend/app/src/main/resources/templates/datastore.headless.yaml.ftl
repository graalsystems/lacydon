<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- The HEADLESS Service of a managed data store (ADR 0120): the stable name of each member,
     `<pod>.<headless>.<namespace>.svc`, by which peers find each other (Qdrant: `--uri` / `--bootstrap`).
     `publishNotReadyAddresses`: a member that is starting must be reachable BEFORE being ready, otherwise
     none becomes so (the quorum waits for its peers). All ports, client and peer; the NetworkPolicy
     decides who reaches what. Owned by the StatefulSet. -->
---
apiVersion: v1
kind: Service
metadata:
  name: ${name}-hl
  namespace: ${namespace}
  labels:
    tenant_id: "${tenant.id?json_string}"
    datastore_id: ${dataStore.id}
    engine: ${engine}
spec:
  clusterIP: None
  publishNotReadyAddresses: true
  selector:
    app: ${name}
  ports:
<#list allPorts as p>
    - name: ${p.name}
      protocol: TCP
      port: ${p.port?c}
      targetPort: ${p.port?c}
</#list>
