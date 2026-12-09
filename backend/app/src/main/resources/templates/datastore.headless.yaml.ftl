<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Le Service HEADLESS d'un magasin géré (ADR 0120) : le nom stable de chaque membre, `<pod>.<headless>.<namespace>.svc`,
     par lequel les pairs se trouvent (Qdrant : `--uri` / `--bootstrap`). `publishNotReadyAddresses` : un membre qui
     démarre doit être joignable AVANT d'être prêt, sinon aucun ne le devient (le quorum attend ses pairs). Tous les ports,
     clients et pairs ; la NetworkPolicy décide qui joint quoi. Possédé par le StatefulSet. -->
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
