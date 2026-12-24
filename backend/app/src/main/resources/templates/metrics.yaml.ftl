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
<#-- 2026-10-06: without a metrics storage declared by the infrastructure, no sidecar (renders empty).
     Before, the template threw on the missing key and made the whole pod that included it fail. -->
<#import "securitycontext.ftl" as securitycontext>
<#if (infrastructureOrDevice.metadata.any()['metric-storage-write-endpoint'])??>
- name: metrics
  <#-- PSA restricted (2026-10-06): this container had NO securityContext; allowPrivilegeEscalation and
       capabilities are not inherited from the pod, admission rejected the whole pod, naming it. -->
  <@indent count=2><@securitycontext.containerSecurityContext/></@indent>
  image: graalsystems/metrics:1.0.0
  imagePullPolicy: IfNotPresent
<#if runCredentialsSecret?? && metricsCredentials??>
  <#-- SEC-4 (2026-10-06): the metrics storage credentials come from the run's Secret, never from the
       command line (pod spec, `ps`). Without them, the collector rejects the upload: nothing leaks. -->
  env:
    - name: GRAAL_METRICS_USERNAME
      valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: GRAAL_METRICS_USERNAME } }
    - name: GRAAL_METRICS_PASSWORD
      valueFrom: { secretKeyRef: { name: "${runCredentialsSecret}", key: GRAAL_METRICS_PASSWORD } }
</#if>
  volumeMounts:
    - mountPath: /graveyard
      name: graveyard-volume
      readOnly: true
  command:
    - /bin/bash
    - "-c"
    - |
      /bin/bash <<'EOF'

      (tcpstat -f 'not (src net (10 or 172.16/12 or 192.168/16) and dst net (10 or 172.16/12 or 192.168/16))' -o 'total=%N,ipv4=%I,ipv6=%V,tcp=%T,udp=%U\n' 2 | xargs -I{} curl --user-agent "container: metrics/tenant_id: ${tenant.id}/project_id: ${job.projectId}/job_id: ${job.id}/run_id: ${run.id}" -s -d  'egress_bytes,tenant_id=${tenant.id},project_id=${job.projectId},job_id=${job.id},run_id=${run.id} {}' -X POST '${infrastructureOrDevice.metadata.any()['metric-storage-write-endpoint']}' -u "$GRAAL_METRICS_USERNAME:$GRAAL_METRICS_PASSWORD") &

      CHILD_PID=$!
      echo "Monitoring child process $CHILD_PID"
      (while true; do if [[ -f "/graveyard/main" ]]; then kill $CHILD_PID; echo "Killed $CHILD_PID because the main container terminated."; fi; sleep 1; done) &
      echo "Wait child process $CHILD_PID"
      wait $CHILD_PID
      if [[ -f "/graveyard/main" ]]; then exit 0; echo "Job completed. Exiting..."; fi

      EOF
</#if>
