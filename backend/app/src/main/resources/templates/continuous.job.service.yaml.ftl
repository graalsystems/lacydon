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
<#-- Le seul point d'entrée d'un job docker CONTINU : un Service ClusterIP, joignable DANS le cluster
     (continuous-job-<id du job>.<namespace>.svc:8080 -> options.port du conteneur). Aucun Ingress, aucune
     URL publique depuis le 2026-11-26 (décision B de Vincent, ADR 0018) : le Role graal-scheduler n'accorde
     pas les Ingresses, et cert-manager aurait posé un Secret TLS dans graal-run (règle 9 de backend/CLAUDE.md).
     La NetworkPolicy du run n'y admet que les pods du MÊME run. -->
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
