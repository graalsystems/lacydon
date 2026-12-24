<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- The headless Service of a distributed training (ADR 0018 "a headless Service: discovery
     between members of the run", ADR 0048). It does ONLY publish one DNS name per pod of the indexed Job:
     <key>-job-<index>.r-<key>.<ns>.svc. Created AFTER the Job, with an ownerReference to it
     (KubernetesJobSchedulerAdapter.deployDistributedService): the garbage collector destroys it with the
     Job. publishNotReadyAddresses: the pods have no readiness probe, they look for each other
     before being "ready". The selector only targets the pods of THIS run (graal.systems/run-id), which
     the user cannot set (their graal.systems/* labels are excluded from the Job template). -->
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
