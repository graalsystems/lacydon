<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- The entry point of the run's STANDALONE Flink cluster (ADR 0044; RunFlinkCluster): RPC (TaskManagers),
     blob (job jars), REST (the `flink run -m` client, the Beam driver). ClusterIP, DNS-1035 name
     (`fjm-<key>`: a letter first). Owned by the run's Job, like the Deployments. -->
<#assign fc = flinkCluster>
---
apiVersion: v1
kind: Service
metadata:
  name: ${fc.service}
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
    project_id: ${job.projectId}
    job_id: ${job.id}
    run_id: ${run.id}
    flink_role: jobmanager
spec:
  type: ClusterIP
  selector:
    run_id: ${run.id}
    flink_role: jobmanager
  ports:
    - { name: rpc, port: ${fc.rpcPort?c}, targetPort: ${fc.rpcPort?c}, protocol: TCP }
    - { name: blob, port: ${fc.blobPort?c}, targetPort: ${fc.blobPort?c}, protocol: TCP }
    - { name: rest, port: ${fc.restPort?c}, targetPort: ${fc.restPort?c}, protocol: TCP }
