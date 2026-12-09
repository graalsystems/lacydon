<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#-- Le point d'entrée du cluster Flink STANDALONE du run (ADR 0044 ; RunFlinkCluster) : RPC (TaskManagers),
     blob (jars des jobs), REST (le client `flink run -m`, le pilote Beam). ClusterIP, nom DNS-1035
     (`fjm-<clé>` : une lettre d'abord). Possédé par le Job du run, comme les Deployments. -->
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
