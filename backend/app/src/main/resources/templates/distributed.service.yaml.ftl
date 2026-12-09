<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Le Service headless d'un entraînement distribué (ADR 0018 « un Service headless : la découverte
     entre membres du run », ADR 0048). Il ne fait QUE publier un nom DNS par pod du Job indexé :
     <clé>-job-<index>.r-<clé>.<ns>.svc. Créé APRÈS le Job, avec une ownerReference vers lui
     (KubernetesJobSchedulerAdapter.deployDistributedService) : le ramasse-miettes le détruit avec le
     Job. publishNotReadyAddresses : les pods n'ont pas de sonde de disponibilité, ils se cherchent
     avant d'être « prêts ». Le sélecteur ne vise que les pods de CE run (graal.systems/run-id), que
     l'utilisateur ne peut pas poser (ses labels graal.systems/* sont écartés du gabarit du Job). -->
---
apiVersion: v1
kind: Service
metadata:
  name: r-${key}
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
    project_id: ${job.projectId}
    job_id: ${job.id}
    run_id: ${run.id}
    graal.systems/run-id: ${run.id}
spec:
  clusterIP: None
  publishNotReadyAddresses: true
  selector:
    graal.systems/run-id: ${run.id}
    pod_type: main
  ports:
    - name: rendezvous
      port: ${distributed.port?c}
      targetPort: ${distributed.port?c}
      protocol: TCP
