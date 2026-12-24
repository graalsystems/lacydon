<#--
 #%L
 Graal Platform
 %%
 Copyright (C) 2024 GraalSystems
 SPDX-License-Identifier: Apache-2.0
 #L%
-->
<#import "securitycontext.ftl" as securitycontext>
<#import "_otel-env.ftl" as otelenv>
<#import "_kerberos.ftl" as krb5>
<#-- The jobmanager of the run's STANDALONE Flink cluster (ADR 0044; RunFlinkCluster): created AFTER the run's
     Job, which owns it (ownerReference set in Java) — the garbage collector deletes it with the Job;
     RunEventWatcher deletes it as soon as the run ends. Run labels (`graal.systems/run-id`: the
     run's NetworkPolicy covers it, only the run reaches it), without a useful ServiceAccount or mounted token,
     PSA restricted, read-only rootfs. No label, environment or affinity of
     the user: those only concern the run's pod. -->
<#assign fc = flinkCluster>
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: ${fc.jobManagerName}
  namespace: ${namespace}
  labels:
    instance_type: "${fc.jobManager.instanceType?json_string}"
    tenant_id: ${tenant.id}
    project_id: ${job.projectId}
    job_id: ${job.id}
    run_id: ${run.id}
    flink_role: jobmanager
<#if kerberos?? && runCredentialsSecret??>
    graal.systems/kerberos-gate: driver
  <#-- Security review of 2026-11-23, no. 1: at 0 replicas until the run's client container starts (after ITS
      successful kinit), then set back to this number by RunEventWatcher: a keytab with the wrong kvno only costs one
      request to the KDC at start-up, not one per pod; a pod re-created during the run whose kinit fails for good
      stops the cluster at the first BackOff (RunEventWatcher#stopKerberosMemberLoop): no restart loop. -->
  annotations:
    graal.systems/replicas: "1"
</#if>
spec:
  replicas: <#if kerberos?? && runCredentialsSecret??>0<#else>1</#if>
  selector:
    matchLabels:
      run_id: ${run.id}
      flink_role: jobmanager
  template:
    metadata:
      labels:
        pod_type: flink-jobmanager
        tenant_id: ${tenant.id}
        project_id: ${job.projectId}
        job_id: ${job.id}
        run_id: ${run.id}
        flink_role: jobmanager
        graal.systems/run-id: ${run.id}
        graal.systems/tenant: "${tenant.id?json_string}"
        graal.systems/project: "${job.projectId?json_string}"
    spec:
      serviceAccountName: ${runnerServiceAccount!"graal-runner"}
      automountServiceAccountToken: false
      enableServiceLinks: false
      <@indent count=6><@securitycontext.podSecurityContext/></@indent>
      volumes:
        - name: flink-scripts
          configMap:
            defaultMode: 493
            name: ${key}-flink-configmap
        - name: tmp-volume
          emptyDir: {}
<#if kerberos?? && runCredentialsSecret??>
<#-- ADR 0114, K1 (2026-11-23): the ticket of THIS pod (the keytab never goes from one pod to another). A kinit that
     fails for good restarts here (Deployment): the run's client waits 600 s for the cluster, then RunEventWatcher
     names the reason (KerberosRunFailures reads all pods of the run). -->
<@krb5.volumes pad="        "/>
      initContainers:
<@krb5.initContainers pad="        " secret=runCredentialsSecret/>
</#if>
      containers:
        - name: flink-jobmanager
          image: ${fc.image}
          imagePullPolicy: IfNotPresent
          <@indent count=10><@securitycontext.containerSecurityContext readOnlyRootFilesystem=true/></@indent>
          args:
            - /graal/jobmanager.sh
          ports:
            - { name: rpc, containerPort: ${fc.rpcPort?c}, protocol: TCP }
            - { name: blob, containerPort: ${fc.blobPort?c}, protocol: TCP }
            - { name: rest, containerPort: ${fc.restPort?c}, protocol: TCP }
          readinessProbe:
            tcpSocket: { port: ${fc.restPort?c} }
            periodSeconds: 5
          env:
          <@otelenv.env pad="            "/>
<#if kerberos?? && runCredentialsSecret??>
<@krb5.env pad="            " javaOptions=true/>
</#if>
            - name: POD_IP
              valueFrom:
                fieldRef:
                  fieldPath: status.podIP
          resources:
            limits:
              cpu: ${instanceTypes[fc.jobManager.instanceType].cpus?c}
              memory: ${instanceTypes[fc.jobManager.instanceType].memory.toMegabytes()?c + 'M'}
            requests:
              cpu: ${instanceTypes[fc.jobManager.instanceType].cpus?c}
              memory: ${instanceTypes[fc.jobManager.instanceType].memory.toMegabytes()?c + 'M'}
          volumeMounts:
            - name: flink-scripts
              mountPath: /graal/jobmanager.sh
              subPath: jobmanager.sh
              readOnly: true
            - name: tmp-volume
              mountPath: /tmp
<#if kerberos?? && runCredentialsSecret??>
<@krb5.mount pad="            "/>
</#if>
<#if runnerImagePullSecret?has_content>
      imagePullSecrets:
      - name: ${runnerImagePullSecret}
</#if>
