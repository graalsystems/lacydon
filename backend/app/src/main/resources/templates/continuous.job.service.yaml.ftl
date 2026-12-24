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
<#-- The only entry point of a CONTINUOUS docker job: a ClusterIP Service, reachable INSIDE the cluster
     (continuous-job-<job id>.<namespace>.svc:8080 -> options.port of the container). No Ingress, no
     public URL since 2026-11-26 (Vincent's decision B, ADR 0018): the graal-scheduler Role does not grant
     Ingresses, and cert-manager would have put a TLS Secret in graal-run (rule 9 of backend/CLAUDE.md).
     The run's NetworkPolicy only admits the pods of the SAME run to it. -->
---
apiVersion: v1
kind: Service
metadata:
  name: continuous-job-${job.id}
  namespace: ${namespace}
  labels:
    tenant_id: ${tenant.id}
    project_id: ${job.projectId}
    job_id: ${job.id}
    run_id: ${run.id}
    type: "continuous-job"
spec:
  selector:
    app: ${key}-continuous-job
  ports:
  - protocol: TCP
    port: 8080 # listening port of incoming traffic
    targetPort: ${job.options.port} # port on which traffic should be forwarded to
    name: http-intern
